import fs from "node:fs";

const inputPath = process.argv[2];
const outputPath = process.argv[3];
if (!inputPath || !outputPath) throw new Error("Usage: node extract_dialogue_only.mjs <input.md> <output.md>");

const lines = fs.readFileSync(inputPath, "utf8").split(/\r?\n/);
let detailsDepth = 0;
const kept = [];
for (const line of lines) {
  const opens = (line.match(/<details(?:\s[^>]*)?>/gi) || []).length;
  const closes = (line.match(/<\/details>/gi) || []).length;
  if (detailsDepth === 0 && opens === 0 && closes === 0) kept.push(line);
  detailsDepth += opens - closes;
  if (detailsDepth < 0) detailsDepth = 0;
}
const normalized = kept.join("\n").replace(/\n{4,}/g, "\n\n\n").trimEnd() + "\n";
fs.writeFileSync(outputPath, normalized, "utf8");
console.log(JSON.stringify({ inputLines: lines.length, outputLines: normalized.split(/\n/).length }));
