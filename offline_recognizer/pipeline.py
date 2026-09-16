from __future__ import annotations

import argparse
import csv
import json
import math
import re
import time
from collections import deque
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Sequence

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from .board_locator import locate_board as locate_board_geometry
from .inventory_count_ocr import InventoryCountOcr

ROWS, COLS = 5, 9
LEGAL_SHAPES = {(1, 2), (1, 3), (1, 4), (2, 2), (2, 3), (2, 4), (3, 3)}


@dataclass(frozen=True)
class Region:
    left: int; top: int; right: int; bottom: int
    @property
    def width(self) -> int: return self.right - self.left
    @property
    def height(self) -> int: return self.bottom - self.top
    def clamp(self, width: int, height: int) -> "Region":
        return Region(max(0, self.left), max(0, self.top), min(width, self.right), min(height, self.bottom))


@dataclass
class CellResult:
    row: int; column: int; state: str; confidence: float
    chromatic_ratio: float; pale_ratio: float; dark_ratio: float; opened_ratio: float
    smoothness: float; edges: list[float]; silhouette_id: int | None = None
    @property
    def address(self) -> str: return f"{chr(65 + self.column)}{self.row + 1}"


@dataclass
class CardResult:
    index: int; card_region: Region; sprite_region: Region; shape: tuple[int, int] | None
    shape_confidence: float; finished: bool; finish_confidence: float
    count_region: Region; remaining_count: int | None; count_text: str
    count_confidence: float; count_evidence: str; appearance_histogram: list[float]


@dataclass
class SilhouetteResult:
    id: int; cells: list[str]; bbox: Region; grey_fraction: float
    third_colour_fraction: float; background_rgb: list[float]; confidence: float


@dataclass
class ObjectResult:
    id: str; phase: str; cells: list[str]; possible_items: list[int]
    item_scores: dict[str, float]; placements: list[list[str]]
    placement_confidence: float; evidence: str


@dataclass
class RecognitionResult:
    source: str; width: int; height: int; elapsed_ms: float
    board: Region | None; board_confidence: float; tray: Region | None
    cells: list[CellResult] = field(default_factory=list)
    cards: list[CardResult] = field(default_factory=list)
    silhouettes: list[SilhouetteResult] = field(default_factory=list)
    objects: list[ObjectResult] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    def to_dict(self) -> dict: return asdict(self)


def luma(rgb: np.ndarray) -> np.ndarray:
    return rgb[..., 0] * (77 / 256) + rgb[..., 1] * (150 / 256) + rgb[..., 2] * (29 / 256)


def address(row: int, col: int) -> str: return f"{chr(65 + col)}{row + 1}"


def annotation_font(image_width: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    """Use at least twice the previous Pillow default overlay font size."""
    size = max(20, round(image_width / 100))
    for candidate in (
        "C:/Windows/Fonts/msyh.ttc",
        "C:/Windows/Fonts/msyhbd.ttc",
        "C:/Windows/Fonts/simhei.ttf",
        "C:/Windows/Fonts/arial.ttf",
        "DejaVuSans.ttf",
    ):
        try:
            return ImageFont.truetype(candidate, size)
        except OSError:
            pass
    return ImageFont.load_default()


def flat_overlay_name(relative: str, suffix: str = "marked") -> str:
    """Name an annotation from the original sample only; dataset groups never leak into it."""
    path = Path(relative)
    extension = path.suffix.lower() if path.suffix.lower() in {".jpg", ".jpeg", ".png"} else ".jpg"
    return f"{path.stem}-{suffix}{extension}"


def cell_bounds(board: Region, row: int, col: int) -> Region:
    return Region(round(board.left + col * board.width / COLS), round(board.top + row * board.height / ROWS),
                  round(board.left + (col + 1) * board.width / COLS), round(board.top + (row + 1) * board.height / ROWS))


def components(mask: np.ndarray, eight: bool = True) -> list[tuple[np.ndarray, np.ndarray]]:
    h, w = mask.shape; seen = np.zeros_like(mask, bool); result = []
    near = ((-1,-1),(-1,0),(-1,1),(0,-1),(0,1),(1,-1),(1,0),(1,1)) if eight else ((-1,0),(0,-1),(0,1),(1,0))
    for sy, sx in zip(*np.nonzero(mask)):
        if seen[sy, sx]: continue
        q = deque([(int(sy), int(sx))]); seen[sy, sx] = True; ys = []; xs = []
        while q:
            y, x = q.popleft(); ys.append(y); xs.append(x)
            for dy, dx in near:
                ny, nx = y + dy, x + dx
                if 0 <= ny < h and 0 <= nx < w and mask[ny, nx] and not seen[ny, nx]:
                    seen[ny, nx] = True; q.append((ny, nx))
        result.append((np.asarray(ys), np.asarray(xs)))
    return result


def largest_component(mask: np.ndarray) -> int: return max((len(y) for y, _ in components(mask)), default=0)


def dilate(mask: np.ndarray, radius: int) -> np.ndarray:
    padded = np.pad(mask, radius); h, w = mask.shape; out = np.zeros_like(mask)
    for dy in range(radius * 2 + 1):
        for dx in range(radius * 2 + 1): out |= padded[dy:dy+h, dx:dx+w]
    return out


def erode(mask: np.ndarray, radius: int) -> np.ndarray:
    padded = np.pad(mask, radius, constant_values=True); h, w = mask.shape; out = np.ones_like(mask)
    for dy in range(radius * 2 + 1):
        for dx in range(radius * 2 + 1): out &= padded[dy:dy+h, dx:dx+w]
    return out


def projection_x(gray: np.ndarray, top: int, bottom: int) -> np.ndarray:
    band = gray[max(1, top):min(gray.shape[0]-1, bottom)]; out = np.zeros(gray.shape[1])
    out[1:-1] = np.mean(np.abs(band[:,:-2]-band[:,2:]) + np.abs(band[:,1:-1]-(band[:,:-2]+band[:,2:])/2), axis=0)
    return out


def projection_y(gray: np.ndarray, left: int, right: int) -> np.ndarray:
    band = gray[:,max(1,left):min(gray.shape[1]-1,right)]; out = np.zeros(gray.shape[0])
    out[1:-1] = np.mean(np.abs(band[:-2]-band[2:]) + np.abs(band[1:-1]-(band[:-2]+band[2:])/2), axis=1)
    return out


def local_max(values: np.ndarray, center: int) -> float:
    return float(np.max(values[max(0,center-1):min(len(values),center+2)]))


def lattice_score(values: np.ndarray, start: int, spacing: int, count: int) -> float:
    lines = sum(local_max(values,start+i*spacing) for i in range(count))/count
    inside = sum(local_max(values,start+i*spacing+spacing//2) for i in range(count-1))/max(1,count-1)
    return lines - .42*inside


def robust_fit(points: Sequence[int]) -> tuple[float,float]:
    slopes = [(points[j]-points[i])/(j-i) for i in range(len(points)) for j in range(i+1,len(points))]
    spacing = float(np.median(slopes)); return float(np.median([p-i*spacing for i,p in enumerate(points)])), spacing


def cluster(values: Sequence[float], tolerance: float) -> list[float]:
    groups = []
    for value in sorted(values):
        if not groups or abs(float(np.mean(groups[-1]))-value)>tolerance: groups.append([value])
        else: groups[-1].append(value)
    return [float(np.mean(group)) for group in groups]


def foreground_masks(pixels: np.ndarray) -> tuple[np.ndarray,np.ndarray]:
    r,g,b = pixels[...,0],pixels[...,1],pixels[...,2]; mx,mn = pixels.max(2),pixels.min(2)
    chromatic = (mx>=95)&(mx-mn>=48)&((np.maximum(r,g)-b>=18)|((r-g>=25)&(b-g>=20)&(r>=80)))
    pale = (~chromatic)&(r>=125)&(g>=110)&(b>=90)&(((r-b>=8)&(r>=g+1))|((r>=175)&(b<=r+4)&(g<=r+5)))
    return chromatic,pale


def appearance_histogram(pixels: np.ndarray, background: np.ndarray | None = None) -> np.ndarray:
    flat = pixels.reshape(-1,3)
    if background is not None: flat = flat[np.max(np.abs(flat-background),axis=1)>28]
    hist = np.zeros(15)
    for rv,gv,bv in flat:
        mx,mn=max(rv,gv,bv),min(rv,gv,bv)
        chroma = mx>=95 and mx-mn>=48 and (max(rv,gv)-bv>=18 or (rv-gv>=25 and bv-gv>=20 and rv>=80))
        pale = not chroma and rv>=125 and gv>=110 and bv>=90 and ((rv-bv>=8 and rv>=gv+1) or (rv>=175 and bv<=rv+4 and gv<=rv+5))
        if not chroma and not pale: continue
        if pale: bucket=12 if rv-bv>=18 else 13 if rv-bv>=8 else 14
        else:
            delta=mx-mn; hue=(gv-bv)/delta if mx==rv else 2+(bv-rv)/delta if mx==gv else 4+(rv-gv)/delta
            bucket=max(0,min(11,int(((hue+6)%6)*2)))
        hist[bucket]+=1
    if hist.sum(): hist/=hist.sum()
    return hist


class OfflineRecognizer:
    """Pure Pillow/NumPy reference pipeline; no Android or OpenCV dependency."""

    def __init__(self) -> None:
        self.inventory_count_ocr = InventoryCountOcr()
        self.last_board_debug: dict = {}
        self.last_tray_debug: dict = {}

    def analyze(self, source: str|Path, output_dir: str|Path|None=None) -> RecognitionResult:
        started=time.perf_counter(); path=Path(source); image=Image.open(path).convert("RGB"); rgb=np.asarray(image,dtype=np.float32)
        board,confidence=self.locate_board(rgb)
        if board is None: return RecognitionResult(str(path),image.width,image.height,(time.perf_counter()-started)*1000,None,0,None,warnings=["未定位到9×5棋盘"])
        tray,cards=self.locate_inventory(rgb,board); cells=self.inspect_cells(rgb,board); silhouettes=self.detect_silhouettes(rgb,board,cells)
        smap={a:s.id for s in silhouettes for a in s.cells}
        for cell in cells:
            if cell.address in smap:
                cell.state="OPEN_OBJECT"; cell.silhouette_id=smap[cell.address]
                cell.confidence=max(cell.confidence,next(s.confidence for s in silhouettes if s.id==cell.silhouette_id))
        objects=self.recognize_objects(rgb,board,cells,cards,silhouettes)
        result=RecognitionResult(str(path),image.width,image.height,(time.perf_counter()-started)*1000,board,confidence,tray,cells,cards,silhouettes,objects)
        if tray is None: result.warnings.append("未定位到三格物品托盘")
        if output_dir is not None: self.write_outputs(image,result,Path(output_dir))
        return result

    def locate_board(self,rgb:np.ndarray)->tuple[Region|None,float]:
        box, confidence, debug = locate_board_geometry(rgb)
        self.last_board_debug = debug
        if box is None:
            return None, confidence
        return Region(box.left, box.top, box.right, box.bottom), confidence

    def locate_board_legacy(self,rgb:np.ndarray)->tuple[Region|None,float]:
        height,width=rgb.shape[:2]; scale=max(1,math.ceil(width/600)); small=np.asarray(Image.fromarray(rgb.astype(np.uint8)).resize((width//scale,height//scale),Image.Resampling.BOX),dtype=np.float32)
        gray=luma(small); sh,sw=gray.shape; vx=projection_x(gray,int(sh*.18),int(sh*.84)); hy=projection_y(gray,int(sw*.39),int(sw*.96)); best=None
        for spacing in range(max(8,round(sh*.05)),max(9,round(sh*.125))+1):
            x0,x1=max(2,int(sw*.34)),min(int(sw*.64),sw-COLS*spacing-2); y0,y1=max(2,int(sh*.14)),min(int(sh*.36),sh-ROWS*spacing-2)
            if x0>x1 or y0>y1: continue
            left=max(range(x0,x1+1),key=lambda x:lattice_score(vx,x,spacing,COLS+1)); top=max(range(y0,y1+1),key=lambda y:lattice_score(hy,y,spacing,ROWS+1))
            score=lattice_score(vx,left,spacing,COLS+1)+lattice_score(hy,top,spacing,ROWS+1)
            if best is None or score>best[0]: best=(score,left,top,spacing)
        if best is None or best[0]<7.5:return None,0
        full=luma(rgb); candidates=[]
        for phase in (0,-1,1):
            score,left,top,spacing=best; left*=scale; top=(top+phase*spacing)*scale; spacing*=scale
            xs=[self.best_line(full,round(left+i*spacing),round(top),round(top+ROWS*spacing),True,max(3,scale*4)) for i in range(COLS+1)]
            ys=[self.best_line(full,round(top+i*spacing),round(left),round(left+COLS*spacing),False,max(3,scale*4)) for i in range(ROWS+1)]
            ox,sx=robust_fit(xs); oy,sy=robust_fit(ys); cell=(sx+sy)/2; cx,cy=ox+COLS*sx/2,oy+ROWS*sy/2
            region=Region(round(cx-COLS*cell/2),round(cy-ROWS*cell/2),round(cx+COLS*cell/2),round(cy+ROWS*cell/2)).clamp(width,height)
            if region.width>=COLS*8 and region.height>=ROWS*8:candidates.append((self.board_quality(rgb,region),region))
        if not candidates:return None,0
        quality,region=max(candidates,key=lambda x:x[0]); return region,float(np.clip((best[0]-7.5)/25*.7+quality*.3,.25,.99))

    @staticmethod
    def best_line(gray:np.ndarray,expected:int,start:int,end:int,vertical:bool,radius:int)->int:
        height,width=gray.shape; limit=width if vertical else height; best=expected; best_score=-1e9
        for p in range(max(2,expected-radius),min(limit-2,expected+radius+1)):
            if vertical: axis=np.arange(max(2,start),min(height-2,end),5); center=gray[axis,p]; a,b=gray[axis,p-2],gray[axis,p+2]
            else: axis=np.arange(max(2,start),min(width-2,end),5); center=gray[p,axis]; a,b=gray[p-2,axis],gray[p+2,axis]
            if not center.size:continue
            candidate=float(np.mean(np.abs(a-b)+np.abs(center-(a+b)/2)+(255-center)*.24))
            if candidate>best_score:best,best_score=p,candidate
        return best

    @staticmethod
    def board_quality(rgb:np.ndarray,board:Region)->float:
        whites=[]; colours=[]
        for row in range(ROWS):
            wr=[];cr=[]
            for col in range(COLS):
                r=cell_bounds(board,row,col); patch=rgb[r.top:r.bottom:6,r.left:r.right:7]; mx,mn=patch.max(2),patch.min(2)
                wr.append(np.mean((mn>=205)&(mx-mn<=34)));cr.append(np.mean((mx-mn>=18)|(mx<205)))
            whites.append(np.mean(wr));colours.append(np.mean(cr))
        return float(np.clip(np.mean(colours)-np.mean(whites)*.45-max(0,whites[0]-np.mean(whites[1:]))*1.8,0,1))

    def locate_inventory(self,rgb:np.ndarray,board:Region)->tuple[Region|None,list[CardResult]]:
        """Locate three equal cards from a bounded set of real horizontal/vertical lines.

        Area-averaged proposal projections deliberately differ from the production point sample:
        this desktop-only path is a high-confidence recovery for raster phases where one internal
        card line becomes stronger than the true tray edge. Multiple top/bottom peaks survive;
        the winner must also expose three legal footprints and credible shared rectangle edges.
        """
        self.last_tray_debug = {"reason": "no candidate"}
        height,width=rgb.shape[:2]
        scale=max(1,math.ceil(width/600))
        small=np.asarray(Image.fromarray(rgb.astype(np.uint8)).resize(
            (width//scale,height//scale),Image.Resampling.BOX),dtype=np.float32)
        gray=luma(small);sh,sw=gray.shape
        vx=projection_x(gray,int(sh*.68),int(sh*.99))
        hy=projection_y(gray,int(sw*.03),int(sw*.52))
        cell=min(board.width/COLS,board.height/ROWS)/scale

        def separated_peaks(start:int,end:int,limit:int=8)->list[tuple[float,int]]:
            start=max(1,start);end=min(len(hy)-2,end)
            ordered=sorted(((float(hy[pos]),pos) for pos in range(start,end+1)),reverse=True)
            kept=[]
            for support,pos in ordered:
                if all(abs(pos-existing)>=3 for _,existing in kept):kept.append((support,pos))
                if len(kept)>=limit:break
            return kept

        tops=separated_peaks(int(sh*.68),int(sh*.91))
        bottoms=separated_peaks(int(sh*.84),sh-2)
        vertical=[]
        for step in range(max(12,int(cell*1.65)),max(13,int(cell*2.30))+1):
            left0,left1=int(sw*.01),min(int(sw*.40),board.left//scale-3*step-2,sw-3*step-2)
            if left0>left1:continue
            for score,left in sorted(((lattice_score(vx,x,step,4),x) for x in range(left0,left1+1)),reverse=True)[:3]:
                vertical.append((float(score),left,step))
        vertical.sort(reverse=True)
        distinct_vertical=[]
        for candidate in vertical:
            _,left,step=candidate
            if any(abs(left-old_left)<3 and abs(step-old_step)<2 for _,old_left,old_step in distinct_vertical):continue
            distinct_vertical.append(candidate)
            if len(distinct_vertical)>=12:break

        cheap=[]
        for line_score,left,step in distinct_vertical:
            pairs=[]
            for top_score,top in tops:
                for bottom_score,bottom in bottoms:
                    span=bottom+1-top
                    if span<step*.72 or span>step*1.38:continue
                    pairs.append((top_score+bottom_score,top,bottom))
            for pair_score,top,bottom in sorted(pairs,reverse=True)[:8]:
                tray=Region(left*scale,top*scale,(left+3*step)*scale,min(height,(bottom+1)*scale))
                if tray.width<board.width/COLS*4 or tray.height<board.height/ROWS*1.05:continue
                cheap.append((line_score+pair_score*.20,tray))

        # Keep a few different rectangles; one strong internal line cannot monopolise the list.
        shortlisted=[]
        for score,tray in sorted(cheap,key=lambda value:value[0],reverse=True):
            if any(abs(tray.left-old.left)<5 and abs(tray.top-old.top)<5 and
                   abs(tray.right-old.right)<5 and abs(tray.bottom-old.bottom)<5
                   for _,old in shortlisted):continue
            shortlisted.append((score,tray))
            if len(shortlisted)>=8:break

        candidates=[]
        for proposal_score,tray in shortlisted:
            cards=self.recognize_cards(rgb,tray)
            valid=sum(c.shape is not None or c.finished for c in cards)
            distinct=len({tuple(sorted(c.shape,reverse=True)) for c in cards if c.shape is not None})
            counts=sum(c.remaining_count is not None for c in cards)
            structure=self.tray_structure_evidence(rgb,tray)
            confidence_sum=sum(c.shape_confidence+c.finish_confidence for c in cards)
            # Deliberately rank evidence in stages instead of mixing unlike scores.
            # Once two rectangles expose the same three-card contents, the stronger
            # original outer-edge proposal wins; an unusually clean internal line
            # must not crop the sprite panel and masquerade as the tray boundary.
            rank=(int(structure["credible"]),valid,distinct,counts,structure["score"],
                  proposal_score,confidence_sum,-abs(tray.height/(tray.width/3.0)-1.0))
            candidates.append((rank,tray,cards,structure,proposal_score))
        if not candidates:return None,[]
        rank,tray,cards,structure,proposal_score=max(candidates,key=lambda value:value[0])
        self.last_tray_debug={
            "reason":"three-card staged rectangle selection",
            "candidate_count":len(shortlisted),
            "rank":list(rank),
            "proposal_score":proposal_score,
            "candidates":[{
                "tray":{"left":candidate_tray.left,"top":candidate_tray.top,
                        "right":candidate_tray.right,"bottom":candidate_tray.bottom},
                "rank":list(candidate_rank),"proposal_score":candidate_proposal,
                "shapes":[card.shape for card in candidate_cards],
                "counts":[card.remaining_count for card in candidate_cards],
                "structure_score":candidate_structure["score"],
            } for candidate_rank,candidate_tray,candidate_cards,candidate_structure,candidate_proposal in candidates],
            **structure,
        }
        return tray,cards

    @staticmethod
    def tray_structure_evidence(rgb:np.ndarray,tray:Region)->dict:
        height,width=rgb.shape[:2]
        if tray.width<60 or tray.height<40:return {"credible":False,"score":0.0}

        def pixel_distance(first:np.ndarray,second:np.ndarray)->int:
            return int(np.max(np.abs(first.astype(np.int16)-second.astype(np.int16))))

        def line_contrast(x:int,y:int,bx:int,by:int,ax:int,ay:int)->int:
            if min(x,bx,ax)<0 or max(x,bx,ax)>=width or min(y,by,ay)<0 or max(y,by,ay)>=height:return 0
            return max(pixel_distance(rgb[by,bx],rgb[ay,ax]),
                       pixel_distance(rgb[y,x],rgb[by,bx]),pixel_distance(rgb[y,x],rgb[ay,ax]))

        def vertical_support(x:int)->float:
            inset=max(3,round(tray.height*.06));samples=[]
            for y in range(max(0,tray.top+inset),min(height,tray.bottom-inset),2):
                samples.append(max(line_contrast(x+s,y,x+s-3,y,x+s+3,y) for s in (-1,0,1))>=30)
            return float(np.mean(samples)) if samples else 0.0

        def horizontal_support(y:int,left:int,right:int)->float:
            inset=max(3,round((right-left)*.06));samples=[]
            for x in range(max(0,left+inset),min(width,right-inset),2):
                samples.append(max(line_contrast(x,y+s,x,y+s-3,x,y+s+3) for s in (-1,0,1))>=30)
            return float(np.mean(samples)) if samples else 0.0

        card_width=tray.width/3.0
        vertical_radius=max(3,round(card_width*.045));horizontal_radius=max(3,round(tray.height*.045))
        vertical=[]
        for boundary in range(4):
            anchor=round(tray.left+boundary*card_width)
            vertical.append(max(vertical_support(anchor+shift) for shift in range(-vertical_radius,vertical_radius+1)))
        horizontal=[]
        for index in range(3):
            left=round(tray.left+index*card_width);right=round(tray.left+(index+1)*card_width)
            horizontal.append(max(horizontal_support(tray.top+shift,left,right) for shift in range(-horizontal_radius,horizontal_radius+1)))
            horizontal.append(max(horizontal_support(tray.bottom+shift,left,right) for shift in range(-horizontal_radius,horizontal_radius+1)))

        histograms=[]
        for index in range(3):
            left=round(tray.left+index*card_width);right=round(tray.left+(index+1)*card_width)
            samples=[]
            for start,end in ((.04,.18),(.82,.96)):
                x0=round(left+(right-left)*start);x1=round(left+(right-left)*end)
                y0=round(tray.top+tray.height*.14);y1=round(tray.top+tray.height*.64)
                stride=max(1,min(right-left,tray.height)//48)
                samples.extend(rgb[y0:y1:stride,x0:x1:stride].reshape(-1,3))
            histogram={}
            for red,green,blue in samples:
                total=max(1,int(red)+int(green)+int(blue));key=(int(red)*12//total)*13+int(green)*12//total
                histogram[key]=histogram.get(key,0)+1
            histograms.append(histogram)

        def intersection(first:dict,second:dict)->float:
            a=max(1,sum(first.values()));b=max(1,sum(second.values()))
            return sum(min(first.get(key,0)/a,second.get(key,0)/b) for key in first.keys()|second.keys())

        background=float(np.mean((intersection(histograms[0],histograms[1]),
                                  intersection(histograms[0],histograms[2]),
                                  intersection(histograms[1],histograms[2]))))
        vavg=float(np.mean(vertical));vmin=float(min(vertical));havg=float(np.mean(horizontal));hmin=float(min(horizontal))
        score=vavg*.38+vmin*.25+havg*.14+hmin*.08+background*.15
        credible=vavg>=.70 and vmin>=.45 and havg>=.50 and hmin>=.25
        return {"credible":credible,"score":score,"vertical_average":vavg,"vertical_minimum":vmin,
                "horizontal_average":havg,"horizontal_minimum":hmin,"background_consistency":background}

    def recognize_cards(self,rgb:np.ndarray,tray:Region)->list[CardResult]:
        result=[]
        for index in range(3):
            card=Region(round(tray.left+index*tray.width/3),tray.top,round(tray.left+(index+1)*tray.width/3),tray.bottom);sprite=self.relative(card,.07,.04,.93,.72);footprint=self.relative(card,.01,.69,.34,.98);count_region=self.relative(card,.62,.70,.99,.99)
            patch=rgb[sprite.top:sprite.bottom,sprite.left:sprite.right];finish_score=self.finish_score(patch);finished=finish_score>=.52;shape,shape_conf=self.recognize_footprint(rgb,footprint,finished)
            count_patch=rgb[count_region.top:count_region.bottom,count_region.left:count_region.right];count=self.inventory_count_ocr.recognize(count_patch)
            conflict=finished and count.count is not None and count.count>0 and count.confidence>=.60
            positive_override=conflict and count.confidence>=.85
            remaining=count.count if positive_override else None if conflict else 0 if finished else count.count
            resolved_finished=finished and not conflict
            evidence="High-confidence positive count overrides visual Finish" if positive_override else "Finish/count conflict; count kept unknown" if conflict else "Finish detected; count=0" if finished else count.evidence
            result.append(CardResult(index,card,sprite,shape,shape_conf,resolved_finished,finish_score,count_region,remaining,count.text,count.confidence,evidence,appearance_histogram(patch,self.perimeter_background(patch)).tolist()))
        return result

    @staticmethod
    def relative(parent:Region,l:float,t:float,r:float,b:float)->Region:return Region(round(parent.left+parent.width*l),round(parent.top+parent.height*t),round(parent.left+parent.width*r),round(parent.top+parent.height*b))
    @staticmethod
    def perimeter_background(patch:np.ndarray)->np.ndarray:
        h,w=patch.shape[:2];i=max(1,min(h,w)//12);return np.median(np.concatenate((patch[i,i:w-i],patch[h-1-i,i:w-i],patch[i:h-i,i],patch[i:h-i,w-1-i])),axis=0)
    @staticmethod
    def finish_score(patch:np.ndarray)->float:
        h,w=patch.shape[:2];center=patch[int(h*.30):int(h*.78),int(w*.12):int(w*.88)];r,g,b=center[...,0],center[...,1],center[...,2];yellow=(r>=165)&(g>=135)&(b<=125)&(r-b>=55)&(g-b>=35)
        return float(np.clip(np.mean(yellow)*24+np.mean(np.count_nonzero(yellow,axis=1)>=max(2,center.shape[1]*.015))*.55+np.mean(luma(center)<115)*.18,0,1))

    def recognize_footprint(self,rgb:np.ndarray,region:Region,dimmed:bool)->tuple[tuple[int,int]|None,float]:
        patch=rgb[region.top:region.bottom,region.left:region.right];mx,mn=patch.max(2),patch.min(2);panel=((mx>=58)&(mx<=250)&(mx-mn<58)) if dimmed else ((mn>175)&(mx-mn<85));panels=[]
        for ys,xs in components(panel,False):
            w,h=xs.max()-xs.min()+1,ys.max()-ys.min()+1
            if region.width*.24<=w<=region.width*.95 and region.height*.20<=h<=region.height*.95:panels.append((len(ys),ys,xs))
        if not panels:return None,0
        _,ys,xs=max(panels,key=lambda x:x[0]);x0,x1,y0,y1=int(xs.min()),int(xs.max()+1),int(ys.min()),int(ys.max()+1);i=max(2,min(x1-x0,y1-y0)//12);inner=patch[y0+i:y1-i,x0+i:x1-i]
        if not inner.size:return None,0
        mx,mn=inner.max(2),inner.min(2);level=float(np.quantile(mx,.75)) if dimmed else 175;dots=(mx<(level-max(12,level*.12) if dimmed else 175))|((mx-mn>65)&(inner[...,2]>inner[...,0]));centers=[]
        for ys,xs in components(dots):
            w,h=xs.max()-xs.min()+1,ys.max()-ys.min()+1
            if w>=2 and h>=2 and len(ys)>=3 and w<=inner.shape[0]/2+2 and h<=inner.shape[0]/2+2:centers.append((len(ys),float(np.mean(xs)),float(np.mean(ys))))
        if not centers:return None,0
        centers=sorted(centers,reverse=True)[:12];tol=max(1.5,inner.shape[0]*.16);candidate=(len(cluster([y for _,_,y in centers],tol)),len(cluster([x for _,x,_ in centers],tol)));orient=LEGAL_SHAPES|{(b,a) for a,b in LEGAL_SHAPES}
        if candidate in orient:return candidate,.60+.35*min(1,len(centers)/(candidate[0]*candidate[1]))
        best=min(orient,key=lambda s:abs(s[0]-candidate[0])+abs(s[1]-candidate[1])+abs(s[0]*s[1]-len(centers))*.4);distance=abs(best[0]-candidate[0])+abs(best[1]-candidate[1]);return (best,max(.35,.62-distance*.12)) if distance<=1 else (None,0)

    def inspect_cells(self,rgb:np.ndarray,board:Region)->list[CellResult]:
        result=[]
        for row in range(ROWS):
            for col in range(COLS):
                region=cell_bounds(board,row,col);ix,iy=max(3,round(region.width*.1)),max(3,round(region.height*.1));patch=rgb[region.top+iy:region.bottom-iy:2,region.left+ix:region.right-ix:2];r,g,b=patch[...,0],patch[...,1],patch[...,2];mx,mn=patch.max(2),patch.min(2);chroma,pale=foreground_masks(patch);fg=chroma|pale
                covered=(r<105)&(b-r>=30)&(b>=105)&(g>=60);opened=(r>=90)&(b-r>=10)&(g-r>=6)&(g>=120)&(b>=140);dark=(mx<165)&(mx-mn<=60);cr,pr,cor,op,dr=map(float,(np.mean(chroma),np.mean(pale),np.mean(covered),np.mean(opened),np.mean(dark)));largest=largest_component(fg);connected=largest/max(1,fg.size)
                if self.selected(rgb,region):state,confidence="SELECTED",.92
                elif (op>=.1 or cor<.26) and (cr>=.018 or (np.mean(fg)>=.025 and largest>=6 and connected>=.018)):state,confidence="OPEN_FRAGMENT",min(.98,.58+connected*2.3+cr)
                elif dr>=.1:state,confidence="OPEN_OBJECT",min(.92,.52+dr)
                elif cor>=.26:state,confidence="CLOSED",min(.97,.62+cor)
                elif largest>=3 or op<.65:state,confidence="UNCERTAIN",.42
                else:state,confidence="OPEN_EMPTY",min(.96,.55+op*.4)
                result.append(CellResult(row,col,state,confidence,cr,pr,dr,op,self.smoothness(patch),self.edge_occupancy(rgb,region)))
        return result

    @staticmethod
    def smoothness(patch:np.ndarray)->float:
        dx=np.max(np.abs(patch[:,1:]-patch[:,:-1]),2);dy=np.max(np.abs(patch[1:]-patch[:-1]),2);return float((np.count_nonzero(dx<=26)+np.count_nonzero(dy<=26))/max(1,dx.size+dy.size))
    @staticmethod
    def selected(rgb:np.ndarray,region:Region)->bool:
        patch=rgb[region.top:region.bottom:3,region.left:region.right:3];r,g,b=patch[...,0],patch[...,1],patch[...,2];green=(r>=100)&(g>=205)&(g-r>=35)&(g-b>=65);h,w=green.shape;bands=[green[:max(1,int(h*.16))],green[:,-max(1,int(w*.16)):],green[-max(1,int(h*.16)):],green[:,:max(1,int(w*.16))]];center=green[h//4:max(h//4+1,3*h//4),w//4:max(w//4+1,3*w//4)]
        return sum(np.mean(band)>=.018 for band in bands)>=2 and np.mean(center)>=.06
    @staticmethod
    def edge_occupancy(rgb:np.ndarray,region:Region)->list[float]:
        patch=rgb[region.top:region.bottom,region.left:region.right];h,w=patch.shape[:2];perimeter=np.concatenate((patch[max(1,h//10),w//5:4*w//5],patch[h//5:4*h//5,-1-max(1,w//10)],patch[-1-max(1,h//10),w//5:4*w//5],patch[h//5:4*h//5,max(1,w//10)]));background=np.median(perimeter,axis=0)
        def score(line:np.ndarray)->float:
            occupied=np.max(np.abs(line-background),axis=1)>=34;longest=current=0
            for value in occupied:current=current+1 if value else 0;longest=max(longest,current)
            return float(.55*np.mean(occupied)+.45*longest/max(1,len(occupied)))
        ix,iy=max(1,round(w*.06)),max(1,round(h*.06));return [score(patch[iy,ix:w-ix]),score(patch[iy:h-iy,w-1-ix]),score(patch[h-1-iy,ix:w-ix]),score(patch[iy:h-iy,ix])]

    def detect_silhouettes(self,rgb:np.ndarray,board:Region,cells:list[CellResult])->list[SilhouetteResult]:
        crop=rgb[board.top:board.bottom,board.left:board.right];reduced=np.asarray(Image.fromarray(crop.astype(np.uint8)).resize((max(1,board.width//2),max(1,board.height//2)),Image.Resampling.BOX),dtype=np.float32);h,w=reduced.shape[:2];gray=luma(reduced);chroma=reduced.max(2)-reduced.min(2);grey=np.zeros((h,w),bool);relative_shadow=np.zeros_like(grey);background_like=np.zeros_like(grey);backgrounds={};eligible={(cell.row,cell.column) for cell in cells if cell.state in {"OPEN_OBJECT","OPEN_EMPTY","UNCERTAIN"}};neutral_board=chroma<=45;global_cut=np.quantile(gray[neutral_board],.84);global_background=np.median(reduced[neutral_board&(gray>=global_cut)],axis=0)
        for row in range(ROWS):
            for col in range(COLS):
                x0,x1=round(col*w/COLS),round((col+1)*w/COLS);y0,y1=round(row*h/ROWS),round((row+1)*h/ROWS);cell=reduced[y0:y1,x0:x1];cy=gray[y0:y1,x0:x1];cc=chroma[y0:y1,x0:x1];neutral=cc<=38
                background=np.median(cell[neutral&(cy>=np.quantile(cy[neutral],.72))],axis=0) if np.any(neutral) else global_background
                background_y=float(luma(background.reshape(1,1,3))[0,0]);global_background_y=float(luma(global_background.reshape(1,1,3))[0,0])
                if np.max(np.abs(background-global_background))>55 or background_y<global_background_y-45:background=global_background;background_y=global_background_y
                local_background=np.max(np.abs(cell-background),axis=2)<=42;local_shadow=(cy>=max(35,background_y-175))&(cy<=background_y-24)&~local_background;background_like[y0:y1,x0:x1]=local_background;grey[y0:y1,x0:x1]=local_shadow&(cc<=60)
                relative_background=global_background if (row,col) in eligible and background_y<global_background_y-18 else background;relative_background_y=float(luma(relative_background.reshape(1,1,3))[0,0]);relative_background_like=np.max(np.abs(cell-relative_background),axis=2)<=42;relative_candidate=(cy>=max(35,relative_background_y-175))&(cy<=relative_background_y-24)&~relative_background_like
                backgrounds[(row,col)]=relative_background
                if (row,col) in eligible:relative_shadow[y0:y1,x0:x1]=relative_candidate&(cc>20)
        cell_area=w*h/(ROWS*COLS);accepted=[];accepted_cells=[];cell_lookup={(cell.row,cell.column):cell for cell in cells}
        for candidate,relative in ((grey,False),(relative_shadow,True)):
            closed=erode(dilate(candidate,2),2)
            for ys,xs in sorted(components(closed),key=lambda x:len(x[0]),reverse=True):
                if len(ys)<cell_area*.035:continue
                component=np.zeros_like(closed);component[ys,xs]=True;occupied=set()
                for row in range(ROWS):
                    for col in range(COLS):
                        x0,x1=round(col*w/COLS),round((col+1)*w/COLS);y0,y1=round(row*h/ROWS),round((row+1)*h/ROWS)
                        if np.mean(component[y0:y1,x0:x1])>=.025:occupied.add((row,col))
                if len(occupied)<2:continue
                row_span=max(row for row,_ in occupied)-min(row for row,_ in occupied)+1;col_span=max(col for _,col in occupied)-min(col for _,col in occupied)+1;envelope=row_span*col_span
                if envelope>max(rows*cols for rows,cols in LEGAL_SHAPES) or len(occupied)/envelope<.80 or max(cell_lookup[cell].opened_ratio for cell in occupied)<.25 or max(cell_lookup[cell].dark_ratio for cell in occupied)<.08:continue
                usable=np.zeros_like(component)
                for row,col in occupied:
                    x0,x1=round(col*w/COLS),round((col+1)*w/COLS);y0,y1=round(row*h/ROWS),round((row+1)*h/ROWS);ix,iy=max(1,round((x1-x0)*.06)),max(1,round((y1-y0)*.06));usable[y0+iy:y1-iy,x0+ix:x1-ix]=True
                if relative:
                    silhouette_rgb=np.median(reduced[component],axis=0);silhouette_error=np.max(np.abs(reduced-silhouette_rgb),axis=2);fit=float(np.mean(silhouette_error[component]<=48));usable_gray=gray[usable];bright_cut=np.quantile(usable_gray,.62);bright=usable&(gray>=bright_cut);normalised=reduced/np.maximum(1,np.sum(reduced,axis=2,keepdims=True));background_chromaticity=np.median(normalised[bright],axis=0);background_family=(gray>=float(luma(silhouette_rgb.reshape(1,1,3))[0,0])+18)&(np.max(np.abs(normalised-background_chromaticity),axis=2)<=.10);third=float(np.sum(usable&~(silhouette_error<=48)&~background_family)/max(1,np.sum(usable)))
                    if third>.14 or fit<.70 or float(np.median(gray[bright])-luma(silhouette_rgb.reshape(1,1,3))[0,0])<24:continue
                else:
                    third=float(np.sum(usable&~grey&~background_like)/max(1,np.sum(usable)));fit=float(np.mean(chroma[component]<=60))
                    if third>.14 or fit<.70:continue
                bg=np.median(np.asarray([backgrounds[cell] for cell in occupied]),axis=0);confidence=float(np.clip(.55+(.14-third)*1.8+(fit-.70)*.65,0,.995));bbox=Region(board.left+int(xs.min()*2),board.top+int(ys.min()*2),board.left+int((xs.max()+1)*2),board.top+int((ys.max()+1)*2));overlap=next((index for index,prior in enumerate(accepted_cells) if occupied&prior),None)
                if overlap is not None:
                    combined=accepted_cells[overlap]|occupied;combined_rows=max(row for row,_ in combined)-min(row for row,_ in combined)+1;combined_cols=max(col for _,col in combined)-min(col for _,col in combined)+1;combined_envelope=combined_rows*combined_cols
                    if combined_envelope>max(rows*cols for rows,cols in LEGAL_SHAPES) or len(combined)/combined_envelope<.80:continue
                    prior=accepted[overlap];accepted_cells[overlap]=combined;prior.cells=[address(r,c) for r,c in sorted(combined)];prior.bbox=Region(min(prior.bbox.left,bbox.left),min(prior.bbox.top,bbox.top),max(prior.bbox.right,bbox.right),max(prior.bbox.bottom,bbox.bottom));prior.grey_fraction=max(prior.grey_fraction,fit);prior.third_colour_fraction=min(prior.third_colour_fraction,third);prior.confidence=max(prior.confidence,confidence);continue
                accepted_cells.append(occupied);accepted.append(SilhouetteResult(len(accepted)+1,[address(r,c) for r,c in sorted(occupied)],bbox,fit,third,bg.tolist(),confidence))
        return accepted

    def recognize_objects(self,rgb:np.ndarray,board:Region,cells:list[CellResult],cards:list[CardResult],silhouettes:list[SilhouetteResult])->list[ObjectResult]:
        result=[]
        for silhouette in silhouettes:
            scores={}
            for card in cards:
                if card.shape:scores[str(card.index)]=1.0 if any(self.rectangle_matches(set(silhouette.cells),*shape) for shape in {card.shape,(card.shape[1],card.shape[0])}) else .15
            possible=[int(k) for k,v in scores.items() if v==max(scores.values(),default=0)];result.append(ObjectResult(f"C{silhouette.id}","COMPLETED",silhouette.cells,possible,scores,[silhouette.cells],silhouette.confidence,"跨格连通域；相对棋盘主题的背景+剪影两色解释"))
        lit={(cell.row,cell.column) for cell in cells if cell.state=="OPEN_FRAGMENT" and cell.silhouette_id is None}
        for index,group in enumerate(self.cell_groups(lit),1):
            pixels=np.concatenate([rgb[(reg:=cell_bounds(board,row,col)).top:reg.bottom,reg.left:reg.right].reshape(-1,3) for row,col in group]);observed=appearance_histogram(pixels);scores={}
            for card in cards:
                hist=np.asarray(card.appearance_histogram);denom=np.linalg.norm(observed)*np.linalg.norm(hist);scores[card.index]=float(np.dot(observed,hist)/denom) if denom else 0
            possible=[i for i,score in scores.items() if cards[i].shape and not cards[i].finished and score>=max(.25,max(scores.values(),default=0)-.18)];placements=self.legal_placements(group,possible,cards,cells);confidence=0 if not placements else 1 if len(placements)==1 else max(.2,1/len(placements));result.append(ObjectResult(f"L{index}","LIT",[address(r,c) for r,c in sorted(group)],possible,{str(k):v for k,v in scores.items()},placements[:20],confidence,"颜色直方图匹配 + 合法矩形摆放枚举"))
        return result

    @staticmethod
    def rectangle_matches(cells:set[str],rows:int,cols:int)->bool:
        points={(int(a[1])-1,ord(a[0])-65) for a in cells}
        if len(points)!=rows*cols:return False
        r0,c0=min(r for r,_ in points),min(c for _,c in points);return points=={(r,c) for r in range(r0,r0+rows) for c in range(c0,c0+cols)}
    @staticmethod
    def cell_groups(cells:set[tuple[int,int]])->list[set[tuple[int,int]]]:
        remaining=set(cells);groups=[]
        while remaining:
            seed=remaining.pop();group={seed};queue=[seed]
            while queue:
                row,col=queue.pop()
                for point in ((row-1,col),(row+1,col),(row,col-1),(row,col+1)):
                    if point in remaining:remaining.remove(point);group.add(point);queue.append(point)
            groups.append(group)
        return groups
    @staticmethod
    def legal_placements(observed:set[tuple[int,int]],items:list[int],cards:list[CardResult],cells:list[CellResult])->list[list[str]]:
        states={(cell.row,cell.column):cell.state for cell in cells};placements=[]
        for item in items:
            shape=cards[item].shape
            if shape is None:continue
            for rows,cols in {shape,(shape[1],shape[0])}:
                for r0 in range(ROWS-rows+1):
                    for c0 in range(COLS-cols+1):
                        footprint={(r,c) for r in range(r0,r0+rows) for c in range(c0,c0+cols)}
                        if observed<=footprint and all(states[p] in {"CLOSED","SELECTED","OPEN_FRAGMENT","UNCERTAIN"} for p in footprint):placements.append([address(r,c) for r,c in sorted(footprint)])
        return list({tuple(p):p for p in placements}.values())

    @staticmethod
    def write_outputs(image:Image.Image,result:RecognitionResult,output:Path,overlay_name:str="overlay.jpg",write_json:bool=True)->None:
        output.mkdir(parents=True,exist_ok=True)
        if write_json:(output/"result.json").write_text(json.dumps(result.to_dict(),ensure_ascii=False,indent=2),encoding="utf-8")
        overlay=image.convert("RGBA");draw=ImageDraw.Draw(overlay);width=image.width;font=annotation_font(width)
        if result.board:
            board=result.board;draw.rectangle((board.left,board.top,board.right,board.bottom),outline=(0,255,220,255),width=max(2,width//800));colours={"CLOSED":(30,130,255,220),"SELECTED":(0,255,100,240),"OPEN_EMPTY":(230,230,230,220),"OPEN_FRAGMENT":(255,160,0,240),"OPEN_OBJECT":(170,80,255,240),"UNCERTAIN":(255,40,80,240)}
            for cell in result.cells:
                region=cell_bounds(board,cell.row,cell.column);colour=colours[cell.state];draw.rectangle((region.left,region.top,region.right,region.bottom),outline=colour,width=max(1,width//1200));draw.text((region.left+3,region.top+3),f"{cell.address} {cell.state[0]}",font=font,fill=colour,stroke_width=2,stroke_fill=(0,0,0,255))
        if result.tray:draw.rectangle((result.tray.left,result.tray.top,result.tray.right,result.tray.bottom),outline=(255,0,220,255),width=max(2,width//800))
        for card in result.cards:
            region=card.count_region;draw.rectangle((region.left,region.top,region.right,region.bottom),outline=(255,220,0,255),width=max(1,width//1200));label="?" if card.remaining_count is None else str(card.remaining_count);draw.text((region.left+3,region.top+3),f"x{label} {card.count_confidence:.2f}",font=font,fill=(255,220,0,255),stroke_width=2,stroke_fill=(0,0,0,255))
        for silhouette in result.silhouettes:
            box=silhouette.bbox;draw.rectangle((box.left,box.top,box.right,box.bottom),outline=(255,40,40,255),width=max(2,width//600));draw.text((box.left+6,box.top+6),f"S{silhouette.id} third={silhouette.third_colour_fraction:.3f}",font=font,fill=(255,40,40,255),stroke_width=3,stroke_fill=(255,255,255,255))
        overlay.convert("RGB").save(output/overlay_name,quality=93)


FIRST_ROUND_OBJECTS=[(0,{"B1","B2","B3"}),(1,{"B4","C4","D4","E4"}),(1,{"A5","B5","C5","D5"}),(0,{"E5","F5","G5"}),(2,{"D1","E1","D2","E2","D3","E3"}),(0,{"G2","G3","G4"}),(1,{"F1","F2","F3","F4"}),(0,{"I1","I2","I3"})]


def first_round_truth(root:Path)->dict[str,dict[str,str]]:
    annotations={}
    for line in (root/"file_tree.txt").read_text(encoding="utf-8").splitlines():
        match=re.search(r"(Screenshot_.*?\.jpg)\s+(.*)",line)
        if match:annotations[match.group(1)]=match.group(2)
    opened=set();truth={}
    for name,note in annotations.items():
        selected=set();match=re.search(r"已翻开([A-I][1-5](?: [A-I][1-5])*)",note)
        if match:opened|=set(match.group(1).split())
        match=re.search(r"已选择([A-I][1-5](?: [A-I][1-5])*)",note)
        if match:selected=set(match.group(1).split())
        states={}
        for row in range(ROWS):
            for col in range(COLS):
                a=address(row,col);obj=next((cells for _,cells in FIRST_ROUND_OBJECTS if a in cells),None);states[a]="SELECTED" if a in selected else "CLOSED" if a not in opened else "OPEN_EMPTY" if obj is None else "OPEN_OBJECT" if obj<=opened else "OPEN_FRAGMENT"
        truth[name]=states
    return truth


def run_dataset(root:Path,output:Path)->dict:
    from .dataset_policy import dataset_images, silhouette_evaluation_is_applicable
    recognizer=OfflineRecognizer();output.mkdir(parents=True,exist_ok=True);truth=first_round_truth(root);rows=[];images=dataset_images(root,{".jpg",".jpeg",".png"})
    for index,path in enumerate(images,1):
        result=recognizer.analyze(path)
        relative=path.relative_to(root).as_posix()
        with Image.open(path) as source:
            recognizer.write_outputs(source.convert("RGB"),result,output/"annotated",flat_overlay_name(relative),False)
        negative=path.parent.name=="others" or "21-11-21-376" in path.name;expected=truth.get(path.name);exact=accuracy=precision=recall=None;silhouette_applicable=silhouette_evaluation_is_applicable(path,root)
        if expected and result.board:
            actual={cell.address:cell.state for cell in result.cells};exact=actual==expected;accuracy=sum(actual.get(a)==state for a,state in expected.items())/45;expected_s={a for a,state in expected.items() if state=="OPEN_OBJECT"};actual_s={a for silhouette in result.silhouettes for a in silhouette.cells};precision=len(expected_s&actual_s)/len(actual_s) if actual_s else (1 if not expected_s else 0);recall=len(expected_s&actual_s)/len(expected_s) if expected_s else 1
        if not silhouette_applicable:precision=recall=None
        rows.append({"file":str(path.relative_to(root)),"board_detected":result.board is not None,"expected_negative":negative,"negative_correct":(result.board is None)==negative,"board_confidence":round(result.board_confidence,4),"cards":len(result.cards),"shapes":" ".join("?" if card.shape is None else f"{card.shape[0]}x{card.shape[1]}" for card in result.cards),"finish":" ".join(str(card.index+1) for card in result.cards if card.finished),"uncertain":sum(cell.state=="UNCERTAIN" for cell in result.cells),"silhouettes":len(result.silhouettes),"silhouette_applicable":silhouette_applicable,"cell_exact":exact,"cell_accuracy":accuracy,"silhouette_precision":precision,"silhouette_recall":recall,"elapsed_ms":round(result.elapsed_ms,1)});print(f"[{index}/{len(images)}] {path.name}: board={result.board is not None} cards={len(result.cards)} silhouettes={len(result.silhouettes)}")
    with (output/"summary.csv").open("w",newline="",encoding="utf-8-sig") as handle:writer=csv.DictWriter(handle,fieldnames=list(rows[0].keys()));writer.writeheader();writer.writerows(rows)
    labelled=[row for row in rows if row["cell_accuracy"] is not None];summary={"image_count":len(rows),"board_detected":sum(row["board_detected"] for row in rows),"negative_correct":sum(row["negative_correct"] for row in rows),"three_cards":sum(row["cards"]==3 for row in rows),"labelled_count":len(labelled),"mean_cell_accuracy":float(np.mean([row["cell_accuracy"] for row in labelled])) if labelled else None,"mean_silhouette_precision":float(np.mean([row["silhouette_precision"] for row in labelled])) if labelled else None,"mean_silhouette_recall":float(np.mean([row["silhouette_recall"] for row in labelled])) if labelled else None,"mean_elapsed_ms":float(np.mean([row["elapsed_ms"] for row in rows])),"rows":rows};(output/"summary.json").write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding="utf-8");return summary


def main(argv:Sequence[str]|None=None)->int:
    parser=argparse.ArgumentParser(description="Independent BA Grid Master recognition pipeline");commands=parser.add_subparsers(dest="command",required=True);single=commands.add_parser("analyze");single.add_argument("image");single.add_argument("--out",default="outputs/offline-recognizer/single");batch=commands.add_parser("dataset");batch.add_argument("--root",default="dataset");batch.add_argument("--out",default="outputs/offline-recognizer/dataset");args=parser.parse_args(argv)
    if args.command=="analyze":result=OfflineRecognizer().analyze(args.image,args.out);print(json.dumps(result.to_dict(),ensure_ascii=False,indent=2));return 0 if result.board else 2
    summary=run_dataset(Path(args.root),Path(args.out));print(json.dumps({k:v for k,v in summary.items() if k!="rows"},ensure_ascii=False,indent=2));return 0


if __name__=="__main__":raise SystemExit(main())
