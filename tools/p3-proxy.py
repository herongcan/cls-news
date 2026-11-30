import http.server, json, ssl, http.client, time, sys

UP = "api.deepseek.com"
LOG = "/tmp/p3/bodies.jsonl"
seq = [0]


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def do_POST(self):
        t0 = time.time()
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n)
        seq[0] += 1
        rec = {"seq": seq[0], "t": round(t0, 3), "path": self.path,
               "body": body.decode("utf-8", "replace"),
               "t_headers": None, "t_first": None, "bytes": 0, "status": None}

        hdrs = {k: v for k, v in self.headers.items()
                if k.lower() in ("authorization", "content-type", "accept")}
        c = http.client.HTTPSConnection(UP, 443, timeout=300, context=ssl.create_default_context())
        try:
            c.request("POST", "/chat/completions", body=body, headers=hdrs)
            r = c.getresponse()
            rec["t_headers"] = round(time.time() - t0, 3)
            rec["status"] = r.status
            self.send_response(r.status)
            ct = r.getheader("Content-Type")
            if ct:
                self.send_header("Content-Type", ct)
            self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Connection", "close")
            self.end_headers()
            resp = []
            while True:
                chunk = r.read1(2048)
                if not chunk:
                    break
                if rec["t_first"] is None:
                    rec["t_first"] = round(time.time() - t0, 3)
                rec["bytes"] += len(chunk)
                if sum(len(x) for x in resp) < 60000:
                    resp.append(chunk)
                self.wfile.write(b"%X\r\n" % len(chunk) + chunk + b"\r\n")
                self.wfile.flush()
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except Exception as e:
            sys.stderr.write("relay error: %r\n" % e)
            rec["error"] = repr(e)
        finally:
            c.close()
            self.close_connection = True
            rec["t_done"] = round(time.time() - t0, 3)
            rec["resp"] = b"".join(resp).decode("utf-8", "replace")
            with open(LOG, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    open(LOG, "w").close()
    srv = http.server.ThreadingHTTPServer(("0.0.0.0", 18200), H)
    print("proxy on 18200", flush=True)
    srv.serve_forever()
