// Serve a built Worker on 127.0.0.1 with its real headers: node site/stage/serve.mjs [worker.js] [port]
import { readFile } from "node:fs/promises";
import { createServer } from "node:http";

const file = process.argv[2] ?? new URL("../dist/worker.js", import.meta.url);
const port = Number(process.argv[3] ?? 8787);
const source = await readFile(file, "utf8");
const { default: worker } = await import(`data:text/javascript;base64,${Buffer.from(source).toString("base64")}`);

createServer(async (req, res) => {
  const reply = await worker.fetch(new Request(`https://babblescribe.com${req.url}`, { method: req.method }));
  res.writeHead(reply.status, Object.fromEntries(reply.headers));
  res.end(Buffer.from(await reply.arrayBuffer()));
}).listen(port, "127.0.0.1", () => console.log(`http://127.0.0.1:${port}/`));
