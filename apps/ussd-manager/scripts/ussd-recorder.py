#!/usr/bin/env python3
"""Records the *127# menu over adb, to write or update a menu script (see menu-scripts/README.md).

Enters menu numbers only. It never answers a free-text prompt (PIN, phone number, amount) or a confirmation screen:
those are recorded and the session is cancelled, so nothing can be sent. Loans, savings and airtime are only listed.

    scripts/ussd-recorder.py paths 35 2 2/1 2/1/1 99/5     # dial these paths, 35 s apart
    scripts/ussd-recorder.py 3 20                          # breadth-first, depth 3, at most 20 dial-ups

Recordings go to $USSD_RECORDINGS (default ~/.escrow-ussd-recon/tree.jsonl), never into the repository: raw screens
can show names, phone numbers and balances. Redact before copying anything into menu-scripts/.
Requires: the phone unlocked and on USB debugging, and the Telebirr SIM as the default calling SIM.
"""
import json, os, re, subprocess, sys, time, xml.etree.ElementTree as ET
from pathlib import Path

OUT = Path(os.environ.get("USSD_RECORDINGS", Path.home() / ".escrow-ussd-recon" / "tree.jsonl"))
CODE = "tel:*127%23"
CONFIRMISH = re.compile(r"confirm|are you sure|\byes\b|agree|accept|subscribe|activate|register|delete|terms", re.I)
NAVIGATION = re.compile(r"main menu|return|back|previous|longcommand", re.I)
DEEP = {"2", "99"}
SIM = re.compile(r"^ethio telecom", re.I)
OPTION = re.compile(r"^\s*(\d{1,3})\s*[.)]\s*(.+?)\s*$", re.M)

def sh(*args, timeout=15):
    return subprocess.run(["adb", "shell", *args], capture_output=True, text=True, timeout=timeout).stdout

def center(bounds):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", bounds))
    return str((x1 + x2) // 2), str((y1 + y2) // 2)

def screen():
    sh("uiautomator", "dump", "/sdcard/ussd-ui.xml")
    xml = sh("cat", "/sdcard/ussd-ui.xml")
    if "<?xml" not in xml:
        return None
    root = ET.fromstring(xml[xml.index("<?xml"):])
    s = {"message": None, "input": None, "buttons": {}, "chooser": None, "sim": None, "focus_phone": False}
    for n in root.iter("node"):
        a = n.attrib
        pkg, rid, text = a.get("package"), a.get("resource-id", "").split("/")[-1], a.get("text", "")
        if pkg == "android" and rid == "button_once":
            s["chooser"] = a["bounds"]
        # The SIM picker: always the ethio telecom SIM (slot 0), the one with Telebirr. Never "remember this choice".
        if pkg != "com.android.phone" and SIM.search(text) and a.get("class", "").endswith("TextView"):
            s["sim"] = a["bounds"]
        if pkg != "com.android.phone":
            continue
        s["focus_phone"] = True
        if rid == "message":
            s["message"] = text
        elif a.get("class", "").endswith("EditText"):
            s["input"] = a["bounds"]
        elif a.get("class", "").endswith("Button"):
            s["buttons"][text.upper()] = a["bounds"]
    return s

def settle(previous=None, wait=25):
    deadline = time.time() + wait
    while time.time() < deadline:
        time.sleep(1.5)
        s = screen()
        if not s:
            continue
        if s["chooser"]:
            sh("input", "tap", *center(s["chooser"]))
            continue
        if s["sim"] and not s["focus_phone"]:
            sh("input", "tap", *center(s["sim"]))
            continue
        msg = s["message"] or ""
        if s["focus_phone"] and msg and "running" not in msg.lower() and msg != previous:
            return s
    return screen()

def close():
    for _ in range(3):
        s = screen()
        if not s or not s["focus_phone"]:
            return
        b = s["buttons"].get("CANCEL") or s["buttons"].get("OK") or s["buttons"].get("DISMISS")
        if b:
            sh("input", "tap", *center(b))
        else:
            sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1.5)

def send(s, value):
    sh("input", "tap", *center(s["input"]))
    sh("input", "text", value)
    sh("input", "tap", *center(s["buttons"]["SEND"]))

def classify(s):
    msg = (s or {}).get("message") or ""
    if not s or not s.get("message"):
        return "nothing"
    if not s["input"]:
        return "final"
    options = OPTION.findall(msg)
    if CONFIRMISH.search(msg):
        return "confirmation"
    if len(options) >= 2:
        return "menu"
    return "prompt"

def walk(path):
    """Dials and follows [path]; returns the screens seen. Cancels at the end, or earlier on any non-menu screen."""
    close()
    sh("input", "keyevent", "KEYCODE_WAKEUP")
    sh("am", "start", "-a", "android.intent.action.CALL", "-d", CODE)
    s = settle()
    seen = [{"path": [], "kind": classify(s), "message": s and s["message"]}]
    for i, choice in enumerate(path):
        if seen[-1]["kind"] != "menu":
            break
        before = s["message"]
        send(s, choice)
        s = settle(before)
        seen.append({"path": path[: i + 1], "kind": classify(s), "message": s and s["message"]})
    close()
    return seen

def walk_paths(paths, gap):
    """Dials each of [paths] (e.g. "2/1") once, unless already recorded, waiting [gap] seconds between dial-ups."""
    known = set()
    if OUT.exists():
        known = {tuple(json.loads(l)["path"]) for l in OUT.read_text().splitlines()}
    todo = [p.split("/") for p in paths if tuple(p.split("/")) not in known]
    for n, path in enumerate(todo, 1):
        if n > 1:
            time.sleep(gap)
        print(f"dial-up {n}/{len(todo)}: {'/'.join(path)} at {time.strftime('%H:%M:%S')}", flush=True)
        for r in walk(path):
            if tuple(r["path"]) not in known:
                known.add(tuple(r["path"]))
                with OUT.open("a") as f:
                    f.write(json.dumps(r, ensure_ascii=False) + "\n")
                print(f"  {'/'.join(r['path']) or '(root)'} [{r['kind']}] {(r['message'] or '').splitlines()[:1]}", flush=True)
    print(f"done: {len(todo)} dial-ups", flush=True)

if __name__ == "__main__" and len(sys.argv) > 1 and sys.argv[1] == "paths":
    walk_paths(sys.argv[3:], gap=int(sys.argv[2]))
    sys.exit(0)

if __name__ == "__main__":
    OUT.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    max_depth = int(sys.argv[1]) if len(sys.argv) > 1 else 3
    budget = int(sys.argv[2]) if len(sys.argv) > 2 else 60
    skip = set(sys.argv[3].split(",")) if len(sys.argv) > 3 else set()
    done, queue, sessions = {}, [[]], 0
    if OUT.exists():
        for line in OUT.read_text().splitlines():
            r = json.loads(line); done[tuple(r["path"])] = r
    while queue and sessions < budget:
        path = queue.pop(0)
        node = done.get(tuple(path))
        if node is None:
            sessions += 1
            for r in walk(path):
                if tuple(r["path"]) not in done:
                    done[tuple(r["path"])] = r
                    with OUT.open("a") as f:
                        f.write(json.dumps(r, ensure_ascii=False) + "\n")
                    print(f"{'/'.join(r['path']) or '(root)'} [{r['kind']}] {(r['message'] or '').splitlines()[:1]}", flush=True)
            node = done.get(tuple(path))
            time.sleep(2)
        if node and node["kind"] == "menu" and len(path) < max_depth:
            for num, label in OPTION.findall(node["message"]):
                child = path + [num]
                if "/".join(child) in skip or NAVIGATION.search(label):
                    continue
                # Only the payout (Send Money) and "Next" branches in depth; loans, savings and airtime are only listed.
                if len(child) > 2 and child[0] not in DEEP:
                    continue
                queue.append(child)
    print(f"sessions={sessions} known={len(done)} queued={len(queue)}", flush=True)
