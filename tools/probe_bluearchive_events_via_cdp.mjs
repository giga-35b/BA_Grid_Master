const [portText] = process.argv.slice(2);
if (!portText) throw new Error("Usage: node probe_bluearchive_events_via_cdp.mjs <port>");
const targets = await fetch(`http://127.0.0.1:${Number(portText)}/json/list`).then((response) => response.json());
const target = targets.find((entry) => entry.type === "page");
if (!target?.webSocketDebuggerUrl) throw new Error("No Chrome page target found");
const socket = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((resolve, reject) => {
  socket.addEventListener("open", resolve, { once: true });
  socket.addEventListener("error", reject, { once: true });
});
let id = 1;
const pending = new Map();
socket.addEventListener("message", (event) => {
  const message = JSON.parse(event.data);
  const waiter = pending.get(message.id);
  if (!waiter) return;
  pending.delete(message.id);
  if (message.error) waiter.reject(new Error(JSON.stringify(message.error)));
  else waiter.resolve(message.result);
});
function command(method, params = {}) {
  const requestId = id++;
  return new Promise((resolve, reject) => {
    pending.set(requestId, { resolve, reject });
    socket.send(JSON.stringify({ id: requestId, method, params }));
  });
}
const expression = `(() => {
  const describe = (element) => ({
    tag: element.tagName,
    id: element.id,
    className: String(element.className || "").slice(0, 160),
    links: element.querySelectorAll("a[href]").length,
    text: (element.innerText || "").replace(/\\s+/g, " ").trim().slice(0, 240)
  });
  const eventElements = [...document.querySelectorAll("[id*='event' i], [class*='event' i]")]
    .filter((element) => element.querySelectorAll("a[href]").length >= 2)
    .slice(0, 80)
    .map(describe);
  const headings = [...document.querySelectorAll("h1,h2,h3")]
    .map((element) => ({ id: element.id, text: element.innerText.trim() }))
    .filter((entry) => /event/i.test(entry.id + " " + entry.text));
  const links = [...document.querySelectorAll("a[href^='/wiki/']")]
    .map((anchor) => ({ href: anchor.getAttribute("href"), text: anchor.innerText.trim() }))
    .filter((entry) => entry.text && !entry.href.includes(":"));
  return {
    href: location.href,
    title: document.title,
    readyState: document.readyState,
    bodyLength: document.body?.innerText.length || 0,
    eventElements,
    headings,
    links: links.slice(0, 250)
  };
})()`;
const result = await command("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true });
if (result.exceptionDetails) throw new Error(result.exceptionDetails.text);
process.stdout.write(`${JSON.stringify(result.result.value, null, 2)}\n`);
socket.close();
