"""Read-only probe of the Reolink doorbell: RTSP SDP (with ONVIF backchannel), ONVIF event topics, HTTP device info.
Reads the login from ../doorbell.properties. Never prints the password."""
import base64, datetime, hashlib, json, os, re, socket, sys, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))


def load_props():
    props = {}
    with open(os.path.join(HERE, "..", "doorbell.properties"), encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                props[k.strip()] = v.strip()
    return props["doorbell.ip"], props["doorbell.user"], props["doorbell.password"]


IP, USER, PW = load_props()


def md5(s):
    return hashlib.md5(s.encode()).hexdigest()


class Rtsp:
    def __init__(self, ip, port=554):
        self.sock = socket.create_connection((ip, port), timeout=5)
        self.cseq = 0
        self.realm = self.nonce = None
        self.session = None

    def _auth(self, method, uri):
        if not self.nonce:
            return ""
        ha1 = md5(f"{USER}:{self.realm}:{PW}")
        ha2 = md5(f"{method}:{uri}")
        resp = md5(f"{ha1}:{self.nonce}:{ha2}")
        return (f'Authorization: Digest username="{USER}", realm="{self.realm}", nonce="{self.nonce}", '
                f'uri="{uri}", response="{resp}"\r\n')

    def request(self, method, uri, headers=""):
        for _ in range(2):
            self.cseq += 1
            req = (f"{method} {uri} RTSP/1.0\r\nCSeq: {self.cseq}\r\nUser-Agent: doorbell-probe\r\n"
                   f"{self._auth(method, uri)}{headers}"
                   + (f"Session: {self.session}\r\n" if self.session else "") + "\r\n")
            self.sock.sendall(req.encode())
            status, hdrs, body = self._read()
            if status == 401 and "www-authenticate" in hdrs:
                m = re.search(r'realm="([^"]*)".*nonce="([^"]*)"', hdrs["www-authenticate"])
                self.realm, self.nonce = m.group(1), m.group(2)
                continue
            if "session" in hdrs:
                self.session = hdrs["session"].split(";")[0]
            return status, hdrs, body
        return status, hdrs, body

    def _read(self):
        data = b""
        while True:
            # skip interleaved RTP/RTCP frames ("$" channel len16 payload) that precede the reply
            while data[:1] == b"$" and len(data) >= 4 and len(data) >= 4 + int.from_bytes(data[2:4], "big"):
                data = data[4 + int.from_bytes(data[2:4], "big"):]
            if data[:1] != b"$" and b"\r\n\r\n" in data:
                break
            chunk = self.sock.recv(4096)
            if not chunk:
                break
            data += chunk
        head, _, rest = data.partition(b"\r\n\r\n")
        lines = head.decode(errors="replace").split("\r\n")
        status = int(lines[0].split()[1])
        hdrs = {}
        for ln in lines[1:]:
            if ":" in ln:
                k, v = ln.split(":", 1)
                hdrs[k.strip().lower()] = v.strip()
        n = int(hdrs.get("content-length", 0))
        while len(rest) < n:
            rest += self.sock.recv(4096)
        return status, hdrs, rest[:n].decode(errors="replace")


def rtsp_describe(path, backchannel):
    r = Rtsp(IP)
    uri = f"rtsp://{IP}:554/{path}"
    extra = "Accept: application/sdp\r\n" + ("Require: www.onvif.org/ver20/backchannel\r\n" if backchannel else "")
    status, hdrs, body = r.request("DESCRIBE", uri, extra)
    print(f"\n=== DESCRIBE {path} backchannel={backchannel} -> {status}")
    print(body.strip())
    r.sock.close()


def wsse():
    nonce = os.urandom(16)
    created = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")
    digest = base64.b64encode(hashlib.sha1(nonce + created.encode() + PW.encode()).digest()).decode()
    return (f'<wsse:Security xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" '
            f'xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">'
            f'<wsse:UsernameToken><wsse:Username>{USER}</wsse:Username>'
            f'<wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">{digest}</wsse:Password>'
            f'<wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">{base64.b64encode(nonce).decode()}</wsse:Nonce>'
            f'<wsu:Created>{created}</wsu:Created></wsse:UsernameToken></wsse:Security>')


def onvif(service, body, timeout=10, action=None):
    """action: WS-Addressing action; the doorbell rejects PullMessages (HTTP 400) without Action + To headers."""
    url = service if service.startswith("http") else f"http://{IP}:8000/onvif/{service}"
    addressing = ""
    if action:
        addressing = (f'<a:Action s:mustUnderstand="1">{action}</a:Action>'
                      f'<a:To s:mustUnderstand="1">{url.replace("&", "&amp;")}</a:To>')
    env = (f'<?xml version="1.0" encoding="UTF-8"?><s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" '
           f'xmlns:a="http://www.w3.org/2005/08/addressing">'
           f'<s:Header>{addressing}{wsse()}</s:Header><s:Body>{body}</s:Body></s:Envelope>')
    req = urllib.request.Request(url, env.encode(), {"Content-Type": "application/soap+xml; charset=utf-8"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode(errors="replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(errors="replace")


def http_api(cmds):
    url = f"http://{IP}/cgi-bin/api.cgi?cmd=Login"
    login = [{"cmd": "Login", "action": 0, "param": {"User": {"userName": USER, "password": PW}}}]
    req = urllib.request.Request(url, json.dumps(login).encode(), {"Content-Type": "application/json"})
    tok = json.loads(urllib.request.urlopen(req, timeout=8).read())[0]["value"]["Token"]["name"]
    out = {}
    try:
        for cmd, param in cmds:
            body = [{"cmd": cmd, "action": 0, "param": param}]
            req = urllib.request.Request(f"http://{IP}/cgi-bin/api.cgi?cmd={cmd}&token={tok}", json.dumps(body).encode(),
                                         {"Content-Type": "application/json"})
            try:
                out[cmd] = json.loads(urllib.request.urlopen(req, timeout=8).read())[0]
            except Exception as e:  # noqa
                out[cmd] = {"error": str(e)}
    finally:
        body = [{"cmd": "Logout", "action": 0, "param": {}}]
        req = urllib.request.Request(f"http://{IP}/cgi-bin/api.cgi?cmd=Logout&token={tok}", json.dumps(body).encode(),
                                     {"Content-Type": "application/json"})
        try:
            urllib.request.urlopen(req, timeout=5).read()
        except Exception:
            pass
    return out


def main():
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    if what in ("all", "rtsp"):
        rtsp_describe("h264Preview_01_main", True)
        rtsp_describe("h264Preview_01_sub", False)
    if what in ("all", "onvif"):
        st, body = onvif("event_service", '<GetEventProperties xmlns="http://www.onvif.org/ver10/events/wsdl"/>')
        print(f"\n=== ONVIF GetEventProperties -> {st}")
        topics = re.search(r"<[^>]*TopicSet[^>]*>(.*?)</[^>]*TopicSet>", body, re.S)
        if topics:
            names = re.findall(r"<(?:tns1:|tt:)?([A-Za-z]+)(?: [^>]*)?>", topics.group(1))
            print("topic elements:", ", ".join(dict.fromkeys(n for n in names if n not in ("MessageDescription", "Source", "Data", "SimpleItemDescription"))))
        else:
            print(body[:600])
    if what in ("all", "http"):
        res = http_api([("GetDevInfo", {}), ("GetEnc", {"channel": 0}), ("GetAudioCfg", {"channel": 0}),
                        ("GetEvents", {"channel": 0}), ("GetRtspUrl", {"channel": 0}), ("GetWebHook", {"channel": 0}),
                        ("GetNetPort", {})])
        print("\n=== HTTP API")
        for k, v in res.items():
            txt = json.dumps(v.get("value", v.get("error", v)))
            txt = txt.replace(PW, "***")
            print(f"{k}: {txt[:900]}")


if __name__ == "__main__":
    main()
