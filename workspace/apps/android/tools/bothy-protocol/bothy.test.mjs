import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import readline from "node:readline";
import { connect, describeItem, describeState, loadSchema } from "./bothy.mjs";

/** A Protocol v3 server speaking line-delimited JSON-RPC without "jsonrpc". */
function fakeServer() {
  const seen = [];
  const server = net.createServer((socket) => {
    const send = (message) => socket.write(`${JSON.stringify(message)}\n`);
    readline.createInterface({ input: socket }).on("line", (line) => {
      const message = JSON.parse(line);
      seen.push(message);
      if (message.method === "initialize") {
        send({
          id: message.id,
          result: {
            protocolVersion: 3,
            serverName: "bothy",
            serverVersion: "test",
            approvalMode: "ASK",
            sandboxMode: "AUTO",
          },
        });
      } else if (message.method === "config/get") {
        send({
          id: message.id,
          result: { revision: 1, providerId: "deepseek", model: "deepseek-chat", approvalMode: "ASK", sandboxMode: "AUTO", reasoningEffort: "high" },
        });
      } else if (message.method === "session/list") {
        send({
          id: message.id,
          result: { items: [{ sessionId: "s1", title: "去世界之窗", status: "IDLE", headSeq: 1 }] },
        });
      } else if (message.method === "session/subscribe") {
        send({ id: message.id, result: { sessionId: message.params.sessionId, cursorSeq: 1 } });
      } else if (message.method === "turn/start") {
        send({ id: message.id, result: { sessionId: message.params.sessionId, turnId: "turn-1" } });
        send({ method: "item/started", params: { sessionId: "s1", turnId: "turn-1", cursorSeq: 2, item: { itemId: "m1", turnId: "turn-1", kind: "agent_message", status: "IN_PROGRESS", text: "路线" } } });
        send({ id: 99, method: "approval/request", params: { sessionId: "s1", turnId: "turn-1", approvalId: "ap-1", callId: "c1", tool: "car_climate", argumentsJson: "{}", domain: "car", reason: "climate" } });
      } else if (message.id === 99) {
        send({ method: "turn/completed", params: { sessionId: "s1", turnId: "turn-1", cursorSeq: 3, status: "COMPLETED", finalResponse: "路线" } });
      }
    });
  });
  return { server, seen };
}

test("a Protocol v3 turn over the socket: handshake, items, an approval answered, completion", async () => {
  const { server, seen } = fakeServer();
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const notes = [];
  let ended;
  const end = new Promise((resolve) => { ended = resolve; });
  const { connection, result: init } = await connect({
    port: server.address().port,
    approvals: true,
    onNotification: (method, params) => {
      notes.push(method);
      if (method === "turn/completed") ended(params.status);
    },
    onRequest: async (method, params) =>
      method === "approval/request" && params.tool === "car_climate"
        ? { sessionId: params.sessionId, approvalId: params.approvalId, decision: "APPROVE_ONCE" }
        : null,
  });
  const config = await connection.request("config/get", {});
  const sessions = await connection.request("session/list", { limit: 20 });
  assert.deepEqual(describeState({ init, config, sessions }).slice(0, 2), [
    "bothy test · protocol 3",
    "sessions: 1 · latest: 去世界之窗 (IDLE)",
  ]);
  await connection.request("session/subscribe", { sessionId: "s1", focus: true });
  await connection.request("turn/start", { sessionId: "s1", inputText: "去世界之窗" });
  assert.equal(await end, "COMPLETED");
  assert.deepEqual(notes, ["item/started", "turn/completed"]);
  assert.deepEqual(seen.find((message) => message.id === 99).result, { sessionId: "s1", approvalId: "ap-1", decision: "APPROVE_ONCE" });
  assert.ok(seen.every((message) => !("jsonrpc" in message)));
  connection.close();
  server.close();
});

test("Protocol v3 SessionItemDto formats cleanly as one line each, quiet ones skipped", () => {
  assert.equal(describeItem({ kind: "user_message", text: "开空调" }), "> 开空调");
  assert.equal(describeItem({ kind: "tool_call", tool: "car_climate", status: "COMPLETED" }), "  [completed] car_climate");
  assert.equal(describeItem({ kind: "reasoning", text: "先查" }), null);
});

test("every method the client sends or waits for is in the protocol's schema", () => {
  const { methods } = loadSchema();
  const source = fs.readFileSync(new URL("./bothy.mjs", import.meta.url), "utf8");
  const named = (pattern) => [...source.matchAll(pattern)].map((match) => match[1]);
  const sent = named(/\.request\("([^"]+)"/g);
  const notified = named(/\.notify\("([^"]+)"/g);
  const awaited = named(/method [!=]== "([^"]+)"/g);

  assert.ok(sent.length > 0 && notified.length > 0 && awaited.length > 0);
  sent.forEach((method) => assert.ok(method in methods.clientRequests, `${method} is no client request`));
  notified.forEach((method) => assert.ok(method in methods.clientNotifications, `${method} is no client notification`));
  awaited.forEach((method) => assert.ok(method in methods.serverNotifications || method in methods.serverRequests, `${method} is not sent by the server`));
});
