"""Read the four stable opacity states of the installed calibration prototype."""
import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("report", type=Path)
parser.add_argument("--serial", required=True)
parser.add_argument("--keep-open", action="store_true", help="Leave the completed probe open for visual comparison")
args = parser.parse_args()
adb = ["adb", "-s", args.serial]

snapshot_command = r"""
dumpsys -t 3 window | sed -n '/mCurrentFocus=/{p;q;}'
dumpsys -t 3 displayfeature | grep -E 'mReadingMode(Enabled|Type|CTLevel)=|mForceDisableEyeCare='
sample() {
    printf 'DBV: '; su -c 'cat /sys/class/backlight/panel0-backlight/brightness'
    su -c /data/local/tmp/pdc-pcc-read-49ff648 | grep 'CRTC 203 '
}
sample
dumpsys -t 4 SurfaceFlinger | awk '/^Display .*HWC layers/{table=1} table{print;if($0=="")table=0;next} /uses(Device|Client)Composition|colorTransformMatrix|displayBrightnessNits|Dim Layer|SOLID_COLOR/{print}'
sample
"""

def device(*command):
    return subprocess.check_output([*adb, *command], text=True, timeout=15)

def layout():
    result = device("exec-out", "uiautomator", "dump", "/proc/self/fd/1")
    first = result.index("<?xml")
    end = result.index("</hierarchy>") + len("</hierarchy>")
    return ET.fromstring(result[first:end])

def wait_for(label, seconds=15):
    deadline = time.monotonic() + seconds
    while True:
        tree = layout()
        if any(node.get("text") == label for node in tree.iter("node")):
            return tree
        if time.monotonic() >= deadline:
            visible = [node.get("text") for node in tree.iter("node") if node.get("text")]
            raise RuntimeError(f"Missing {label!r}. Visible test labels: {visible[:6]}")
        time.sleep(0.25)

def tap(tree, label):
    node = next(node for node in tree.iter("node") if node.get("text") == label)
    if node.get("enabled") != "true":
        raise RuntimeError(f"{label!r} is disabled")
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds", "")))
    if right <= left or bottom <= top:
        raise RuntimeError(f"{label!r} is off-screen")
    device("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))

power = device("shell", "dumpsys -t 2 power | sed -n '/mWakefulness=/{p;q;}'")
if "mWakefulness=Awake" not in power:
    raise SystemExit("Device asleep. Unlock once before starting a device test.")
device("shell", "am", "start", "-W", "-n", "xyz.cirno.pseudodcdimming/.SettingsActivity")
page = wait_for("硬件色层测试")
tap(page, "硬件色层测试")
dialog = wait_for("开始测试")
if not any(node.get("text") == "9.1000" for node in dialog.iter("node")):
    raise RuntimeError("The initial calibration target was not 9.1000%")
tap(dialog, "开始测试")

completed = False
try:
    with args.report.open("x") as report:
        for percent in (0, 10, 30, 60, 0):
            label = f"{percent}%"
            tree = wait_for(label)
            tap(tree, label)
            confirmed = wait_for(label)
            if not any(node.get("text") == label and node.get("checked") == "true"
                       for node in confirmed.iter("node")):
                raise RuntimeError(f"{label} was not selected")
            data = device("shell", snapshot_command)
            report.write(f"=== {label} ===\n{data}\n")
            report.flush()
            values = re.findall(r"^DBV: (\d+)", data, re.MULTILINE)
            print(label, f"DBV {','.join(values)}",
                  f"hardware dim layers {len(re.findall(r'hwc: layer=.*composition=SOLID_COLOR', data))}",
                  f"GPU composition {'yes' if 'usesClientComposition=true' in data else 'no'}",
                  flush=True)
    completed = True
finally:
    focus = device("shell", "dumpsys -t 3 window | sed -n '/mCurrentFocus=/{p;q;}'")
    if "CalibrationActivity" in focus and (not args.keep_open or not completed):
        device("shell", "input", "keyevent", "KEYCODE_BACK")
