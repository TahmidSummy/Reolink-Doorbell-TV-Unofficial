"""Send a short test tone to the doorbell speaker over the ONVIF RTSP backchannel (G.711 mu-law, 8 kHz)."""
import math, struct, sys, time
from probe import Rtsp, IP

REQ = "Require: www.onvif.org/ver20/backchannel\r\n"


def ulaw(sample):
    BIAS, CLIP = 0x84, 32635
    sign = 0x80 if sample < 0 else 0
    sample = min(abs(sample), CLIP) + BIAS
    exp = 7
    mask = 0x4000
    while exp > 0 and not (sample & mask):
        exp -= 1
        mask >>= 1
    mant = (sample >> (exp + 3)) & 0x0F
    return ~(sign | (exp << 4) | mant) & 0xFF


def main():
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 3.0
    uri = f"rtsp://{IP}:554/h264Preview_01_sub"
    r = Rtsp(IP)
    st, h, sdp = r.request("DESCRIBE", uri, "Accept: application/sdp\r\n" + REQ)
    print("DESCRIBE", st)
    # find the sendonly audio track
    track, pt = None, 0
    for sec in sdp.split("m=")[1:]:
        if sec.startswith("audio") and "a=sendonly" in sec:
            track = [l.split(":", 1)[1].strip() for l in sec.splitlines() if l.startswith("a=control:")][0]
            pt = int(sec.split()[3])
            print("backchannel:", [l.strip() for l in sec.splitlines() if "rtpmap" in l], "control", track)
    if not track:
        print("no backchannel track")
        return
    st, h, _ = r.request("SETUP", f"{uri}/{track}", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n" + REQ)
    print("SETUP", st, h.get("transport"), "session:", h.get("session"))
    ch = 0
    if "interleaved=" in h.get("transport", ""):
        ch = int(h["transport"].split("interleaved=")[1].split("-")[0])
    st, h, _ = r.request("PLAY", uri, "Range: npt=0.000-\r\n" + REQ)
    print("PLAY", st)
    if st != 200:
        return
    r.sock.setsockopt(6, 1, 1)  # TCP_NODELAY
    seq, ts, ssrc = 1, 0, 0x1234ABCD
    n_frames = int(seconds * 50)
    start = time.monotonic()
    for i in range(n_frames):
        # two-tone "ding-dong" style beep so it is clearly a test
        freq = 880 if (i // 25) % 2 == 0 else 660
        payload = bytes(ulaw(int(12000 * math.sin(2 * math.pi * freq * (ts + k) / 8000))) for k in range(160))
        rtp = struct.pack("!BBHII", 0x80, pt | (0x80 if i == 0 else 0), seq & 0xFFFF, ts, ssrc) + payload
        r.sock.sendall(b"$" + bytes([ch]) + struct.pack("!H", len(rtp)) + rtp)
        seq += 1
        ts += 160
        delay = start + (i + 1) * 0.02 - time.monotonic()
        if delay > 0:
            time.sleep(delay)
    print(f"sent {n_frames} frames in {time.monotonic() - start:.2f}s")
    time.sleep(2.5)  # doorbell buffers ~2 s before playing
    r.sock.settimeout(3)
    try:
        st, h, _ = r.request("TEARDOWN", uri)
        print("TEARDOWN", st)
    except Exception as e:
        print("TEARDOWN no clean reply:", type(e).__name__)
    r.sock.close()


if __name__ == "__main__":
    main()
