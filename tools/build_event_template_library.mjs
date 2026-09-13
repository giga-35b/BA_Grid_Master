import crypto from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";

const workspaceRoot = path.resolve(import.meta.dirname, "..");
const templateRoot = path.join(workspaceRoot, "offline_recognizer", "event_templates");
const sourcesRoot = path.join(templateRoot, "sources");
const outputPath = path.join(templateRoot, "library.json");

const CANONICAL_SIZES = [
  [2, 1],
  [3, 1],
  [4, 1],
  [2, 2],
  [3, 2],
  [4, 2],
  [3, 3],
];

const EVENTS = [
  {
    id: 0,
    slug: "schale-settlement-task-with-general-student-council",
    displayName: "SCHALE Settlement Task with General Student Council",
    referenceChineseName: "总决算",
  },
  {
    id: 1,
    slug: "descent-of-the-five-senses",
    displayName: "Descent of the Five Senses",
    referenceChineseName: "五尘来降",
  },
  {
    id: 2,
    slug: "secret-midnight-party-oni-holds-a-bell",
    displayName: "Secret Midnight Party ~ Oni Holds a Bell ~",
    referenceChineseName: "千年睡衣",
  },
  {
    id: 3,
    slug: "a-flower-blooms-among-the-hundred-honorable-sea-showdown",
    displayName: "A Flower Blooms Among The Hundred ～ Honorable Sea Showdown ～",
    referenceChineseName: "百花缭乱泳装",
  },
  {
    id: 4,
    slug: "dive-into-ocean",
    displayName: "Dive into OCEAN!",
    referenceChineseName: "潜水部",
  },
];

function normalizedSize(width, height) {
  return `${Math.max(width, height)}x${Math.min(width, height)}`;
}

function inspectPng(bytes) {
  if (bytes.length < 26 || bytes.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a") {
    throw new Error("File is not a PNG");
  }
  const colorType = bytes[25];
  return {
    width: bytes.readUInt32BE(16),
    height: bytes.readUInt32BE(20),
    colorType,
    hasAlpha: colorType === 4 || colorType === 6,
  };
}

function parseFileOrdinal(fileName) {
  const match = fileName.match(/_(\d+)\.png$/i);
  if (!match) throw new Error(`Cannot parse file ordinal: ${fileName}`);
  return Number(match[1]);
}

function orientationOf(columns, rows) {
  if (columns === rows) return "square";
  return columns > rows ? "horizontal" : "vertical";
}

const eventRecords = [];
for (const event of EVENTS) {
  const eventDirectory = path.join(sourcesRoot, event.slug);
  const manifestPath = path.join(eventDirectory, "collection.json");
  const manifest = JSON.parse(await fs.readFile(manifestPath, "utf8"));
  const sourceAssets = new Map();

  for (const asset of manifest.assets) {
    const wikiSize = asset.size?.wiki;
    const match = wikiSize?.match(/^(\d+)x(\d+)$/i);
    if (!match) throw new Error(`${event.slug}: missing or invalid wiki size for ${asset.fileName}`);
    const width = Number(match[1]);
    const height = Number(match[2]);
    const key = normalizedSize(width, height);
    if (sourceAssets.has(key)) throw new Error(`${event.slug}: duplicate canonical size ${key}`);
    sourceAssets.set(key, { asset, wikiWidth: width, wikiHeight: height });
  }

  const items = [];
  for (let index = 0; index < CANONICAL_SIZES.length; index++) {
    const itemIndex = index + 1;
    const [canonicalColumns, canonicalRows] = CANONICAL_SIZES[index];
    const canonicalKey = `${canonicalColumns}x${canonicalRows}`;
    const source = sourceAssets.get(canonicalKey);
    if (!source) throw new Error(`${event.slug}: missing item ${itemIndex} (${canonicalKey})`);

    const assetPath = path.join(eventDirectory, source.asset.localFile);
    const bytes = await fs.readFile(assetPath);
    const png = inspectPng(bytes);
    const sha256 = crypto.createHash("sha256").update(bytes).digest("hex");
    if (sha256 !== source.asset.sha256) throw new Error(`${event.slug}: SHA-256 mismatch for ${source.asset.fileName}`);
    if (png.width % 160 !== 0 || png.height % 160 !== 0) {
      throw new Error(`${event.slug}: PNG canvas is not aligned to the 160 px grid: ${source.asset.fileName}`);
    }
    const nativeColumns = png.width / 160;
    const nativeRows = png.height / 160;
    if (normalizedSize(nativeColumns, nativeRows) !== canonicalKey) {
      throw new Error(
        `${event.slug}: canvas ${nativeColumns}x${nativeRows} conflicts with canonical ${canonicalKey}: ${source.asset.fileName}`,
      );
    }
    if (!png.hasAlpha) throw new Error(`${event.slug}: PNG has no alpha channel: ${source.asset.fileName}`);

    items.push({
      itemIndex,
      canonicalSize: { columns: canonicalColumns, rows: canonicalRows },
      nativeGrid: { columns: nativeColumns, rows: nativeRows },
      initialOrientation: orientationOf(nativeColumns, nativeRows),
      needsQuarterTurnForCanonical: nativeColumns !== canonicalColumns || nativeRows !== canonicalRows,
      orientationBasis: "png_canvas_aspect_ratio",
      sourceFileOrdinal: parseFileOrdinal(source.asset.fileName),
      sourceItemName: source.asset.itemName,
      fileName: source.asset.fileName,
      imagePath: path.relative(templateRoot, assetPath).replaceAll(path.sep, "/"),
      pixels: { width: png.width, height: png.height },
      sha256,
    });
  }

  if (sourceAssets.size !== CANONICAL_SIZES.length) {
    throw new Error(`${event.slug}: expected exactly ${CANONICAL_SIZES.length} unique sizes, found ${sourceAssets.size}`);
  }

  eventRecords.push({
    eventId: event.id,
    slug: event.slug,
    displayName: event.displayName,
    referenceChineseName: event.referenceChineseName,
    wikiUrl: manifest.event.wikiUrl,
    itemCount: items.length,
    items,
  });
}

const library = {
  schemaVersion: 1,
  generatedAt: new Date().toISOString(),
  status: "metadata_confirmed_assets_pending_visual_review",
  gridUnitPixels: 160,
  eventIdPolicy: "implementation_order; SCHALE settlement is 0 and Dive into OCEAN is 4",
  itemIndexPolicy: "1..7 maps to 2x1, 3x1, 4x1, 2x2, 3x2, 4x2, 3x3",
  orientationPolicy: "native PNG canvas aspect ratio; canonical dimensions always store the longer side first",
  canonicalSizes: CANONICAL_SIZES.map(([columns, rows], index) => ({
    itemIndex: index + 1,
    columns,
    rows,
  })),
  events: eventRecords,
};

await fs.writeFile(outputPath, `${JSON.stringify(library, null, 2)}\n`);
process.stdout.write(
  `${JSON.stringify({ outputPath, events: eventRecords.length, items: eventRecords.reduce((sum, event) => sum + event.items.length, 0) }, null, 2)}\n`,
);
