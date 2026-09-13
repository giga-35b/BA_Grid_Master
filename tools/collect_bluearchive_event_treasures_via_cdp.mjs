import crypto from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";

const EVENTS_URL = "https://bluearchive.wiki/wiki/Events#eventtable:primary=jp&release=new";
const [portText, outputRootText, modeText = "collect"] = process.argv.slice(2);
if (!portText || !outputRootText || !["collect", "scan"].includes(modeText)) {
  throw new Error(
    "Usage: node collect_bluearchive_event_treasures_via_cdp.mjs <port> <output-root> [collect|scan]",
  );
}

const port = Number(portText);
const outputRoot = path.resolve(outputRootText);
const targets = await fetch(`http://127.0.0.1:${port}/json/list`).then((response) => response.json());
const target = targets.find((entry) => entry.type === "page");
if (!target?.webSocketDebuggerUrl) throw new Error("No Chrome page target found");

const socket = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((resolve, reject) => {
  socket.addEventListener("open", resolve, { once: true });
  socket.addEventListener("error", reject, { once: true });
});

let nextId = 1;
const pending = new Map();
socket.addEventListener("message", (event) => {
  const message = JSON.parse(event.data);
  if (!message.id) return;
  const waiter = pending.get(message.id);
  if (!waiter) return;
  pending.delete(message.id);
  if (message.error) waiter.reject(new Error(JSON.stringify(message.error)));
  else waiter.resolve(message.result);
});

function command(method, params = {}) {
  const id = nextId++;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    socket.send(JSON.stringify({ id, method, params }));
  });
}

function delay(milliseconds) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

async function evaluate(expression) {
  const response = await command("Runtime.evaluate", {
    expression,
    awaitPromise: true,
    returnByValue: true,
  });
  if (response.exceptionDetails) {
    throw new Error(response.exceptionDetails.exception?.description ?? response.exceptionDetails.text);
  }
  return response.result.value;
}

async function navigate(url, timeoutMilliseconds = 45000) {
  await command("Page.navigate", { url });
  const startedAt = Date.now();
  let lastState = null;
  while (Date.now() - startedAt < timeoutMilliseconds) {
    await delay(500);
    lastState = await evaluate(`({
      href: location.href,
      title: document.title,
      readyState: document.readyState,
      bodyLength: document.body?.innerText?.length || 0,
      challenge: /just a moment|checking your browser/i.test(document.title + " " + (document.body?.innerText || "").slice(0, 500))
    })`);
    if (lastState.readyState === "complete" && lastState.bodyLength > 1000 && !lastState.challenge) {
      return lastState;
    }
  }
  throw new Error(`Timed out loading ${url}: ${JSON.stringify(lastState)}`);
}

function slugify(value) {
  return value
    .normalize("NFKD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 100);
}

function fileNameFromUrl(url) {
  return decodeURIComponent(new URL(url).pathname.split("/").at(-1));
}

function originalStaticUrl(fileName) {
  const digest = crypto.createHash("md5").update(fileName).digest("hex");
  return `https://static.wikitide.net/bluearchivewiki/${digest[0]}/${digest.slice(0, 2)}/${encodeURIComponent(fileName).replaceAll("%2F", "/")}`;
}

function inspectPng(bytes) {
  if (bytes.length < 26 || bytes.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a") {
    throw new Error("Downloaded body is not a PNG");
  }
  const colorType = bytes[25];
  return {
    width: bytes.readUInt32BE(16),
    height: bytes.readUInt32BE(20),
    colorType,
    hasAlpha: colorType === 4 || colorType === 6,
  };
}

function parseSize(rowText) {
  const match = rowText.match(/(?:^|\s)([1-4])\s*[x×]\s*([1-4])(?:\s|$)/i);
  if (!match) return null;
  const width = Number(match[1]);
  const height = Number(match[2]);
  return {
    wiki: `${width}x${height}`,
    normalized: `${Math.max(width, height)}x${Math.min(width, height)}`,
  };
}

async function readEvents() {
  await navigate(EVENTS_URL);
  for (let attempt = 0; attempt < 20; attempt++) {
    const count = await evaluate(`document.querySelectorAll("#eventtable tr.visible").length`);
    if (count > 0) break;
    await delay(500);
  }
  return evaluate(`(() => {
    const rows = [...document.querySelectorAll("#eventtable tbody tr.visible")];
    const seen = new Set();
    return rows.map((row) => {
      const cells = [...row.cells];
      const eventCell = row.querySelector("td.event-names") || cells[1] || row;
      const anchors = [...eventCell.querySelectorAll("a[href^='/wiki/']")]
        .filter((anchor) => !["File:", "Category:", "Template:", "Special:", "Help:", "Talk:"].some((prefix) => anchor.getAttribute("href").startsWith("/wiki/" + prefix)));
      const named = anchors.find((anchor) => (anchor.textContent || "").trim());
      const anchor = named || anchors[0];
      if (!anchor) return null;
      const href = new URL(anchor.getAttribute("href"), location.origin).href;
      const name = (named?.textContent || anchor.getAttribute("title") || "").replace(/\\s+/g, " ").trim();
      if (!name || seen.has(href)) return null;
      seen.add(href);
      return { name, url: href, rowText: (row.innerText || "").replace(/\\s+/g, " ").trim() };
    }).filter(Boolean);
  })()`);
}

async function extractInventorySection() {
  return evaluate(`(() => {
    const heading = document.querySelector("#Inventory_Management") ||
      [...document.querySelectorAll("h1,h2,h3,h4,h5,h6")].find((entry) =>
        (entry.textContent || "").replace(/\\s+/g, " ").trim().toLowerCase() === "inventory management");
    const level = heading ? Number(heading.tagName.slice(1)) : null;
    const nodes = [];
    if (heading) {
      const wrapper = heading.closest(".mw-heading") || heading;
      for (let node = wrapper.nextElementSibling; node; node = node.nextElementSibling) {
        const nextHeading = node.matches?.("h1,h2,h3,h4,h5,h6") ? node : node.querySelector?.(":scope > h1,:scope > h2,:scope > h3,:scope > h4,:scope > h5,:scope > h6");
        if (nextHeading && Number(nextHeading.tagName.slice(1)) <= level) break;
        nodes.push(node);
      }
    } else {
      nodes.push(document.body);
    }
    const images = nodes.flatMap((node) => [...node.querySelectorAll("img")]);
    const seen = new Set();
    const assets = [];
    for (const image of images) {
      const anchor = image.closest("a[href*='/wiki/File:']");
      if (!anchor) continue;
      const fileHref = anchor.getAttribute("href") || "";
      const decoded = decodeURIComponent(fileHref);
      const match = decoded.match(/File:(Event_Treasure_[^?#/]+\\.png)/i);
      if (!match || seen.has(match[1])) continue;
      seen.add(match[1]);
      const row = image.closest("tr");
      const cells = row ? [...row.cells].map((cell) => (cell.innerText || "").replace(/\\s+/g, " ").trim()) : [];
      const srcset = (image.getAttribute("srcset") || "").split(",").map((part) => part.trim().split(/\\s+/)[0]).filter(Boolean);
      const candidates = [...srcset, image.currentSrc, image.src].filter(Boolean).map((url) => new URL(url, location.origin).href);
      assets.push({
        fileName: match[1],
        filePageUrl: new URL(fileHref, location.origin).href,
        displayedSrc: candidates.at(-1) || null,
        wikiWidth: Number(image.dataset.fileWidth || 0) || null,
        wikiHeight: Number(image.dataset.fileHeight || 0) || null,
        itemName: cells.length >= 2 ? cells[1] : null,
        rowText: row ? (row.innerText || "").replace(/\\s+/g, " ").trim() : null,
      });
    }
    return {
      found: Boolean(heading) || assets.length > 0,
      detection: heading ? "inventory_management_heading" : assets.length > 0 ? "event_treasure_fallback" : null,
      pageTitle: document.title,
      headingLevel: level,
      assets,
    };
  })()`);
}

async function downloadPng(url) {
  await command("Page.navigate", { url });
  const startedAt = Date.now();
  while (Date.now() - startedAt < 45000) {
    await delay(350);
    const state = await evaluate(`({
      readyState: document.readyState,
      contentType: document.contentType,
      title: document.title
    })`);
    if (state.readyState === "complete" && state.contentType === "image/png") break;
    if (/just a moment/i.test(state.title || "")) continue;
  }
  const fetched = await evaluate(`(async () => {
    const response = await fetch(${JSON.stringify(url)}, { cache: "no-store", credentials: "include" });
    const bytes = new Uint8Array(await response.arrayBuffer());
    let binary = "";
    for (let offset = 0; offset < bytes.length; offset += 0x8000) {
      binary += String.fromCharCode(...bytes.subarray(offset, offset + 0x8000));
    }
    return {
      status: response.status,
      contentType: response.headers.get("content-type") || "",
      base64: btoa(binary),
    };
  })()`);
  if (fetched.status !== 200 || !fetched.contentType.toLowerCase().includes("image/png")) {
    throw new Error(`Unexpected response ${fetched.status} ${fetched.contentType}: ${url}`);
  }
  return Buffer.from(fetched.base64, "base64");
}

await command("Page.enable");
await command("Runtime.enable");
await fs.mkdir(outputRoot, { recursive: true });

const events = await readEvents();
events.push({
  name: "SCHALE Settlement Task with General Student Council",
  url: "https://bluearchive.wiki/wiki/Events/Mini_Event/SCHALE_Settlement_Task_with_General_Student_Council",
  rowText: "Linked by Dive into OCEAN! as the preceding Inventory Management mini-event",
  discovery: "linked_predecessor",
});
process.stdout.write(`EVENTS ${events.length}\n`);
const report = {
  schemaVersion: 1,
  source: EVENTS_URL,
  filter: { primary: "jp", release: "new" },
  generatedAt: new Date().toISOString(),
  mode: modeText,
  scanned: [],
};

for (let index = 0; index < events.length; index++) {
  const event = events[index];
  process.stdout.write(`[${index + 1}/${events.length}] ${event.name} ... `);
  try {
    await navigate(event.url);
    const section = await extractInventorySection();
    if (!section.found) {
      report.scanned.push({ ...event, status: "no_inventory_management" });
      process.stdout.write("skip\n");
      await delay(450);
      continue;
    }
    const assets = section.assets.map((asset) => {
      const size = parseSize(asset.rowText || "");
      return {
        ...asset,
        sourceUrl: originalStaticUrl(asset.fileName),
        size,
      };
    });
    if (assets.length === 0) {
      report.scanned.push({ ...event, status: "inventory_without_treasure_images" });
      process.stdout.write("section found, 0 assets\n");
      continue;
    }
    const pageSlug = slugify(decodeURIComponent(new URL(event.url).pathname.split("/").at(-1)));
    const eventSlug = pageSlug || slugify(event.name);
    const eventDirectory = path.join(outputRoot, eventSlug);
    const rawDirectory = path.join(eventDirectory, "raw");
    await fs.mkdir(rawDirectory, { recursive: true });
    const downloaded = [];
    for (let assetIndex = 0; assetIndex < assets.length; assetIndex++) {
      const asset = assets[assetIndex];
      const destination = path.join(rawDirectory, asset.fileName);
      let bytes;
      let reused = false;
      try {
        bytes = await fs.readFile(destination);
        inspectPng(bytes);
        reused = true;
      } catch {
        bytes = await downloadPng(asset.sourceUrl);
        await fs.writeFile(destination, bytes);
      }
      const png = inspectPng(bytes);
      downloaded.push({
        ...asset,
        localFile: path.relative(eventDirectory, destination).replaceAll(path.sep, "/"),
        bytes: bytes.length,
        sha256: crypto.createHash("sha256").update(bytes).digest("hex"),
        png,
        reused,
        reviewStatus: "downloaded_unreviewed",
      });
      if (!reused) await delay(250);
    }
    const manifest = {
      schemaVersion: 1,
      event: { name: event.name, slug: eventSlug, wikiUrl: event.url },
      sourceListUrl: EVENTS_URL,
      collectedAt: new Date().toISOString(),
      status: "downloaded_unreviewed",
      manualReview: "pending",
      expectedUniqueSizes: ["2x1", "3x1", "4x1", "2x2", "3x2", "4x2", "3x3"],
      assets: downloaded,
    };
    await fs.writeFile(path.join(eventDirectory, "collection.json"), `${JSON.stringify(manifest, null, 2)}\n`);
    report.scanned.push({
      ...event,
      status: "downloaded_unreviewed",
      eventSlug,
      assetCount: downloaded.length,
      sizes: downloaded.map((asset) => asset.size?.normalized).filter(Boolean),
    });
    process.stdout.write(`${downloaded.length} assets\n`);
  } catch (error) {
    report.scanned.push({ ...event, status: "error", error: String(error?.stack || error) });
    process.stdout.write(`ERROR ${error.message}\n`);
    await delay(1000);
  }
}

report.summary = report.scanned.reduce(
  (summary, entry) => {
    summary[entry.status] = (summary[entry.status] || 0) + 1;
    return summary;
  },
  {},
);
await fs.writeFile(path.join(outputRoot, "collection-index.json"), `${JSON.stringify(report, null, 2)}\n`);
process.stdout.write(`SUMMARY ${JSON.stringify(report.summary)}\n`);
socket.close();
