"""Wait for a doorbell press and report how each channel sees it: ONVIF PullPoint and HTTP GetEvents polling.
Exits a few seconds after the first press, or after the timeout (seconds, default 600)."""
import json, re, sys, threading, time, urllib.request
import probe
from probe import IP, USER, PW, onvif

T0 = time.monotonic()
seen = {"onvif": None, "http": None}
stop = threading.Event()


def log(msg):
    print(f"[{time.monotonic() - T0:7.2f}s] {msg}", flush=True)


def onvif_loop():
    st, body = onvif("event_service",
                     '<CreatePullPointSubscription xmlns="http://www.onvif.org/ver10/events/wsdl">'
                     '<InitialTerminationTime>PT15M</InitialTerminationTime></CreatePullPointSubscription>')
    m = re.search(r"<[^>]*Address[^>]*>([^<]+)<", body)
    if st != 200 or not m:
        log(f"ONVIF subscribe failed {st}: {body[:300]}")
        return
    addr = m.group(1)
    log(f"ONVIF PullPoint subscribed at {addr}")
    while not stop.is_set():
        st, body = onvif(addr, '<PullMessages xmlns="http://www.onvif.org/ver10/events/wsdl">'
                               '<Timeout>PT3S</Timeout><MessageLimit>20</MessageLimit></PullMessages>', timeout=15,
                         action="http://www.onvif.org/ver10/events/wsdl/PullPointSubscription/PullMessagesRequest")
        if st != 200:
            log(f"ONVIF pull error {st}: {body[:200]}")
            time.sleep(1)
            continue
        for msg in re.findall(r"<wsnt:NotificationMessage>.*?</wsnt:NotificationMessage>", body, re.S):
            topic = re.search(r"<wsnt:Topic[^>]*>([^<]+)<", msg)
            items = re.findall(r'SimpleItem Name="([^"]+)" Value="([^"]*)"', msg)
            op = re.search(r'PropertyOperation="([^"]+)"', msg)
            t = topic.group(1) if topic else "?"
            log(f"ONVIF {t} {op.group(1) if op else ''} {items}")
            if "Visitor" in t and ("State", "true") in items and op and op.group(1) == "Changed":
                seen["onvif"] = seen["onvif"] or time.monotonic() - T0
    onvif(addr, '<Unsubscribe xmlns="http://docs.oasis-open.org/wsn/b-2"/>')


def http_loop():
    def call(cmd, param, tok=None):
        url = f"http://{IP}/cgi-bin/api.cgi?cmd={cmd}" + (f"&token={tok}" if tok else "")
        req = urllib.request.Request(url, json.dumps([{"cmd": cmd, "action": 0, "param": param}]).encode(),
                                     {"Content-Type": "application/json"})
        return json.loads(urllib.request.urlopen(req, timeout=8).read())[0]
    tok = call("Login", {"User": {"userName": USER, "password": PW}})["value"]["Token"]["name"]
    last = None
    try:
        while not stop.is_set():
            v = call("GetEvents", {"channel": 0}, tok)["value"]
            state = (v["visitor"]["alarm_state"], v["md"]["alarm_state"], v["ai"]["people"]["alarm_state"])
            if state != last:
                log(f"HTTP visitor={state[0]} motion={state[1]} people={state[2]}")
                last = state
            if state[0] == 1:
                seen["http"] = seen["http"] or time.monotonic() - T0
            time.sleep(0.4)
    finally:
        call("Logout", {}, tok)


def main():
    timeout = float(sys.argv[1]) if len(sys.argv) > 1 else 600
    threads = [threading.Thread(target=onvif_loop, daemon=True), threading.Thread(target=http_loop, daemon=True)]
    for t in threads:
        t.start()
    log("waiting for a press...")
    end = time.monotonic() + timeout
    first = None
    while time.monotonic() < end:
        if first is None and (seen["onvif"] or seen["http"]):
            first = time.monotonic()
        if first and time.monotonic() - first > 8:
            break
        time.sleep(0.2)
    stop.set()
    for t in threads:
        t.join(timeout=20)
    log(f"RESULT press seen by: ONVIF at {seen['onvif']}, HTTP at {seen['http']}")


if __name__ == "__main__":
    main()
