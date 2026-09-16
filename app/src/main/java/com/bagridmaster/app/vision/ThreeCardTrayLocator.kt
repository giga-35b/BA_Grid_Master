package com.bagridmaster.app.vision

import com.bagridmaster.app.analysis.ScreenRegion
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Bounded first-pass geometry. No OCR, item templates, or theme-specific colours. */
internal class ThreeCardTrayLocator {
    data class Candidate(val region: ScreenRegion, val score: Double, val topInteriorSupport: Double = 0.0)

    fun locate(frame: RgbaFrame, board: ScreenRegion, viewport: ScreenRegion): List<Candidate> {
        val scale = ceil(frame.width / 600.0).toInt().coerceAtLeast(1)
        val x0 = (viewport.left / scale + 1).coerceAtLeast(1)
        val x1 = min(board.left / scale - 1, (viewport.left + viewport.width * .56).toInt() / scale)
        val y0 = (viewport.top + viewport.height * .62).toInt() / scale
        val y1 = min(frame.height / scale - 2, viewport.bottom / scale - 2)
        if (x1 - x0 < 30 || y1 - y0 < 20) return emptyList()
        val w = x1 - x0 + 1
        val h = y1 - y0 + 1
        fun rgb(x: Int,y: Int): Int {
            val sx = (x * scale + scale / 2).coerceIn(0,frame.width-1)
            val sy = (y * scale + scale / 2).coerceIn(0,frame.height-1)
            val p = sy * frame.rowStrideBytes + sx * 4
            return ((frame.rgba8888[p].toInt() and 255) shl 16) or
                ((frame.rgba8888[p+1].toInt() and 255) shl 8) or (frame.rgba8888[p+2].toInt() and 255)
        }
        fun distance(a: Int,b: Int): Int = max(abs((a shr 16 and 255)-(b shr 16 and 255)),
            max(abs((a shr 8 and 255)-(b shr 8 and 255)),abs((a and 255)-(b and 255))))
        val colors = IntArray(w*h) { rgb(x0+it%w,y0+it/w) }
        fun pixel(x: Int,y: Int) = colors[y.coerceIn(0,h-1)*w+x.coerceIn(0,w-1)]
        val vertical = Array(w) { IntArray(h+1) }
        val horizontal = Array(h) { IntArray(w+1) }
        for (y in 0 until h) for (x in 0 until w) {
            val c = pixel(x,y)
            val vx = max(distance(pixel(x-1,y),pixel(x+1,y)),max(distance(c,pixel(x-1,y)),distance(c,pixel(x+1,y)))) >= 24
            val hy = max(distance(pixel(x,y-1),pixel(x,y+1)),max(distance(c,pixel(x,y-1)),distance(c,pixel(x,y+1)))) >= 24
            vertical[x][y+1] = vertical[x][y] + if (vx) 1 else 0
            horizontal[y][x+1] = horizontal[y][x] + if (hy) 1 else 0
        }
        fun v(x: Int,from: Int,to: Int): Double {
            val a=from.coerceIn(0,h); val b=to.coerceIn(a,h)
            if (b<=a) return 0.0
            return (-1..1).maxOf { d -> val p=vertical[(x+d).coerceIn(0,w-1)]; (p[b]-p[a]).toDouble()/(b-a) }
        }
        fun horizontalSupport(y: Int,from: Int,to: Int): Double {
            val a=from.coerceIn(0,w); val b=to.coerceIn(a,w)
            if (b<=a) return 0.0
            return (-1..1).maxOf { d -> val p=horizontal[(y+d).coerceIn(0,h-1)]; (p[b]-p[a]).toDouble()/(b-a) }
        }
        val peaks = mutableListOf<Int>()
        for (y in (1 until h-1).sortedByDescending { horizontal[it][w] }) {
            if (horizontal[y][w] < w*.16) continue
            if (peaks.none { abs(it-y)<3 }) peaks += y
            if (peaks.size==16) break
        }
        val cell = min(board.width/9.0,board.height/5.0)/scale
        val minStep = max(10,(cell*1.60).roundToInt())
        val maxStep = max(minStep,(cell*2.35).roundToInt())
        val proposals = mutableListOf<Candidate>()
        for (top in peaks.sorted()) for (bottom in peaks.sorted()) {
            val height=bottom-top
            if (height<minStep*.70 || height>maxStep*1.12) continue
            val inset=max(1,height/12)
            val supports=DoubleArray(w) { v(it,top+inset,bottom-inset) }
            val pairBest = mutableListOf<Candidate>()
            for (step in minStep..maxStep) {
                if (height.toDouble()/step !in .70..1.12) continue
                for (left in 1 until w-3*step-1) {
                    val s0=supports[left]; val s1=supports[left+step]
                    val s2=supports[left+2*step]; val s3=supports[left+3*step]
                    val minimum=min(min(s0,s1),min(s2,s3))
                    val average=(s0+s1+s2+s3)*.25
                    if (minimum<.48 || average<.72) continue
                    var hs=0.0; var hmin=1.0
                    for (i in 0..2) for (y in listOf(top,bottom)) {
                        val support=horizontalSupport(y,left+i*step+2,left+(i+1)*step-2)
                        hs+=support; hmin=min(hmin,support)
                    }
                    if (hs/6<.52 || hmin<.22) continue
                    // A repeated frame continuing BELOW a supposed bottom indicates an internal
                    // separator. Require several boundaries, not one decorative hook.
                    val continuation=(0..3).map { v(left+it*step,bottom+3,min(h,bottom+max(6,height/5))) }.sorted()
                    val continues = if (bottom+max(6,height/5)<h) continuation[1] else 0.0
                    val above=(0..3).map { v(left+it*step,max(0,top-max(8,height/3)),top-3) }.sorted()[1]
                    // The top's inner band must resemble the side backgrounds farther inside.
                    var topMatch=0.0
                    for (i in 0..2) for (f in listOf(.16,.84)) {
                        val x=left+i*step+(step*f).roundToInt()
                        val a=pixel(x,top+max(2,height/14)); val b=pixel(x,top+height/3)
                        fun chroma(c:Int):Pair<Double,Double> { val r=c shr 16 and 255;val g=c shr 8 and 255;val bl=c and 255;val sum=max(1,r+g+bl);return r.toDouble()/sum to g.toDouble()/sum }
                        val ca=chroma(a);val cb=chroma(b)
                        topMatch+=(1.0-(abs(ca.first-cb.first)+abs(ca.second-cb.second))/.25).coerceIn(0.0,1.0)
                    }
                    val aspect=(1.0-abs(height.toDouble()/step-.90)/.30).coerceIn(0.0,1.0)
                    if (topMatch/6 < .60) continue
                    val score=average*.28+minimum*.18+(hs/6)*.17+hmin*.07+topMatch/6*.30+
                        aspect*.10-continues*.22-above*.25
                    val region=ScreenRegion((left+x0)*scale,(top+y0)*scale,(left+x0+step*3)*scale,(bottom+y0+1)*scale)
                    if (pairBest.size<3 || score>pairBest.last().score) {
                        pairBest += Candidate(region,score,topMatch/6)
                        pairBest.sortByDescending { it.score }
                        if (pairBest.size>3) pairBest.removeAt(pairBest.lastIndex)
                    }
                }
            }
            proposals += pairBest
        }
        val kept=mutableListOf<Candidate>()
        for (p in proposals.sortedByDescending { it.score }) {
            if (kept.none { abs(it.region.left-p.region.left)<scale*3 && abs(it.region.right-p.region.right)<scale*4 &&
                    abs(it.region.top-p.region.top)<scale*3 && abs(it.region.bottom-p.region.bottom)<scale*3 }) kept+=p
            if (kept.size==6) break
        }
        return kept
    }
}
