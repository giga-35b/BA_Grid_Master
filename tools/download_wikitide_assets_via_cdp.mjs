import fs from "node:fs/promises";
import path from "node:path";

const [portText, outputDirectory, ...urls] = process.argv.slice(2);
if (!portText || !outputDirectory || urls.length === 0) {
  throw new Error("Usage: node download_wikitide_assets_via_cdp.mjs <port> <output-dir> <url...>");
}

const port = Number(portText);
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

async function delay(milliseconds) {
  await new Promise((resolve) => setTimeout(resolve, milliseconds));
}

async function evaluate(expression) {
  const response = await command("Runtime.evaluate", {
    expression,
    awaitPromise: true,
    returnByValue: true,
  });
  if (response.exceptionDetails) {
    throw new Error(response.exceptionDetails.exception?.description ?? "Runtime.evaluate failed");
  }
  return response.result.value;
}

await command("Page.enable");
await command("Runtime.enable");
await fs.mkdir(outputDirectory, { recursive: true });

const results = [];
for (const url of urls) {
  await command("Page.navigate", { url });
  let ready = false;
  for (let attempt = 0; attempt < 20; attempt++) {
    await delay(750);
    const state = await evaluate(`({
      href: location.href,
      title: document.title,
      contentType: document.contentType,
      readyState: document.readyState
    })`);
    if (state.readyState === "complete" && state.contentType === "image/png") {
      ready = true;
      break;
    }
  }
  if (!ready) throw new Error(`Browser did not reach PNG content: ${url}`);

  const fetched = await evaluate(`(async () => {
    const response = await fetch(${JSON.stringify(url)}, { cache: "no-store", credentials: "include" });
    const bytes = new Uint8Array(await response.arrayBuffer());
    let binary = "";
    const chunk = 0x8000;
    for (let offset = 0; offset < bytes.length; offset += chunk) {
      binary += String.fromCharCode(...bytes.subarray(offset, offset + chunk));
    }
    return {
      status: response.status,
      contentType: response.headers.get("content-type") ?? "",
      base64: btoa(binary)
    };
  })()`);
  if (fetched.status !== 200 || !fetched.contentType.toLowerCase().includes("image/png")) {
    throw new Error(`Unexpected response ${fetched.status} ${fetched.contentType}: ${url}`);
  }
  const bytes = Buffer.from(fetched.base64, "base64");
  if (bytes.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a") {
    throw new Error(`Downloaded body is not PNG: ${url}`);
  }
  const fileName = decodeURIComponent(new URL(url).pathname.split("/").at(-1));
  const destination = path.join(outputDirectory, fileName);
  await fs.writeFile(destination, bytes);
  results.push({ url, destination, bytes: bytes.length });
}

socket.close();
process.stdout.write(`${JSON.stringify(results, null, 2)}\n`);
