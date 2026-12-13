#!/usr/bin/env python3
"""A scripted OpenAI-compatible provider on localhost, for the replay's smoke test (replay.py smoke) and nothing else.

It is stateless: it counts the tool results in the request. While there are fewer than --tool-calls of them (and the request offers
tools) it answers with one more tool call: first shell_exec (writes made.txt), web_search and web_read, so every tool path of the
runner is exercised, then shell_read_file again and again; after that it answers with --answer. Usage is sent only when the request asks for
it with stream_options.include_usage, so a commit that never asks shows up with missing token counts.
"""
import argparse
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


SCRIPTED = [
    ("shell_exec", {"command": "echo smoke > made.txt"}),
    ("web_search", {"query": "smoke page"}),
    ("web_read", {"url": "https://smoke.example.test/page"}),
]


def reply(body, tool_calls, answer):
    """The SSE text answering the request body (a dict) the way this fake behaves."""
    messages = body.get("messages", [])
    done = sum(1 for m in messages if m.get("role") == "tool")
    asks_usage = bool((body.get("stream_options") or {}).get("include_usage"))
    prompt_tokens = max(1, len(json.dumps(body)) // 4)
    frames = []
    if body.get("tools") and done < tool_calls:
        name, arguments = SCRIPTED[done] if done < len(SCRIPTED) else ("shell_read_file", {"path": "data.txt"})
        call = {"index": 0, "id": f"call_{done}", "type": "function",
                "function": {"name": name, "arguments": json.dumps(arguments)}}
        frames.append({"choices": [{"delta": {"tool_calls": [call]}}]})
        frames.append({"choices": [{"delta": {}, "finish_reason": "tool_calls"}]})
        completion_tokens = 12
    else:
        frames.append({"choices": [{"delta": {"content": answer}}]})
        frames.append({"choices": [{"delta": {}, "finish_reason": "stop"}]})
        completion_tokens = max(1, len(answer) // 4)
    if asks_usage:
        frames.append({"choices": [], "usage": {"prompt_tokens": prompt_tokens, "completion_tokens": completion_tokens}})
    return "".join(f"data: {json.dumps(f)}\n\n" for f in frames) + "data: [DONE]\n\n"


def make_server(port, tool_calls, answer, status=200):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def _send(self, code, content_type, text):
            data = text.encode()
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            self._send(200, "application/json", json.dumps({"data": [{"id": "fake-model"}]}))

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length) or b"{}")
            if status != 200:
                self._send(status, "application/json", json.dumps({"error": {"message": f"scripted {status}"}}))
            else:
                self._send(200, "text/event-stream", reply(body, tool_calls, answer))

    return ThreadingHTTPServer(("127.0.0.1", port), Handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, default=8801)
    parser.add_argument("--tool-calls", type=int, default=3)
    parser.add_argument("--answer", default="REPLAY-OK-42")
    parser.add_argument("--status", type=int, default=200, help="answer every request with this HTTP status instead")
    args = parser.parse_args()
    server = make_server(args.port, args.tool_calls, args.answer, args.status)
    print(f"fake provider on 127.0.0.1:{server.server_address[1]}", file=sys.stderr)
    server.serve_forever()


if __name__ == "__main__":
    main()
