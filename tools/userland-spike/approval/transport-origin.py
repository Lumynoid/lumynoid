#!/usr/bin/env python3
"""Serve synthetic HTTPS and WebSocket receipts on loopback behind test TLS endpoints."""
import argparse
from http import HTTPStatus
import re
from threading import Thread

from websockets.sync.server import serve


def application(prefix, label, port):
    route = re.compile(rf"/{re.escape(prefix)}/(https|wss)/([a-f0-9]{{32}})")

    def request(conn, req):
        match = route.fullmatch(req.path)
        if match is None or match[1] != label:
            return conn.respond(HTTPStatus.NOT_FOUND, "Not found\n")
        if label == "wss":
            return None
        print(f"RECEIPT {label} {match[2]}", flush=True)
        response = conn.respond(HTTPStatus.OK, f"{label}:{match[2]}\n")
        response.headers["Cache-Control"] = "no-store"
        return response

    def websocket(conn):
        match = route.fullmatch(conn.request.path)
        if conn.recv(timeout=5) != "fixture":
            conn.close(1008)
            return
        print(f"RECEIPT {label} {match[2]}", flush=True)
        conn.send(f"{label}:{match[2]}")

    return serve(websocket, "127.0.0.1", port, process_request=request, compression=None)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prefix")
    parser.add_argument("https_port", type=int)
    parser.add_argument("wss_port", type=int)
    args = parser.parse_args()
    with application(args.prefix, "https", args.https_port) as https:
        with application(args.prefix, "wss", args.wss_port) as wss:
            Thread(target=https.serve_forever, daemon=True).start()
            print("Transport origins ready", flush=True)
            wss.serve_forever()


if __name__ == "__main__":
    main()
