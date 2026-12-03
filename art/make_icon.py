"""Builds the launcher icon from the owner's design (740 px source) as Android adaptive-icon vectors.

Adaptive icons use a 108x108 dp canvas; launchers show roughly the middle 72 dp through their own mask,
and everything important must sit inside the central 66 dp circle. The notepad keeps the design's
proportion (220/370 of the visible icon) and its notches and lines are cut out of the pad (even-odd),
so the same shape also works as the one-colour layer for themed icons (Android 13+).
"""
import sys
out = sys.argv[1]
S = 43.0 / 220.0                       # dp per source px: pad 220 px -> 43 dp
def X(px): return 54 + (px - 368) * S   # source centre 368 px -> canvas centre 54 dp

def rrect(x0, y0, x1, y1, r):
    r = min(r, (x1 - x0) / 2, (y1 - y0) / 2)
    f = lambda v: f"{v:.3f}".rstrip('0').rstrip('.')
    return (f"M{f(x0+r)},{f(y0)} H{f(x1-r)} A{f(r)},{f(r)} 0 0 1 {f(x1)},{f(y0+r)} V{f(y1-r)} "
            f"A{f(r)},{f(r)} 0 0 1 {f(x1-r)},{f(y1)} H{f(x0+r)} A{f(r)},{f(r)} 0 0 1 {f(x0)},{f(y1-r)} "
            f"V{f(y0+r)} A{f(r)},{f(r)} 0 0 1 {f(x0+r)},{f(y0)} Z")

def notch(cx, top, bottom, w):
    """Flat top on the pad's edge, round bottom: cut out of the pad's top edge."""
    r = w / 2
    f = lambda v: f"{v:.3f}".rstrip('0').rstrip('.')
    return f"M{f(cx-r)},{f(top)} H{f(cx+r)} V{f(bottom-r)} A{f(r)},{f(r)} 0 0 1 {f(cx-r)},{f(bottom-r)} Z"

pad_top, pad_bot = X(258), X(478)
parts = [rrect(X(258), pad_top, X(478), pad_bot, 25 * S)]
for cx in (308, 368, 428):
    parts.append(notch(X(cx), pad_top, X(279), 18 * S))
t = 18 * S
for cy, x1 in ((326, 436), (364, 436), (403, 366)):
    parts.append(rrect(X(300), X(cy) - t / 2, X(x1), X(cy) + t / 2, t / 2))
path = " ".join(parts)

open(f"{out}/pad.path", "w").write(path)
vec = lambda color: f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Launcher icon (owner's design): notepad, notches and lines cut out, on the 108 dp adaptive-icon canvas. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="{color}" android:fillType="evenOdd"
        android:pathData="{path}"/>
</vector>
'''
open(f"{out}/ic_launcher_foreground.xml", "w").write(vec("#FFFFFF"))
open(f"{out}/ic_launcher_monochrome.xml", "w").write(vec("#FFFFFF"))
print(path)
