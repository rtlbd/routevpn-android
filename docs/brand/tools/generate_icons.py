"""Generates the RouteVPN logo assets from one geometry (100x100 design box)."""
import os
import sys

import cairosvg

REPO = sys.argv[1]
RES = os.path.join(REPO, "ui/src/main/res")
BRAND = os.path.join(REPO, "docs/brand")

NAVY = "#15212F"
GREEN_LIGHT = "#3B7E5F"
GREEN_DARK = "#2A5E4D"
RED = "#D64E58"
WHITE = "#FFFFFF"
TEXT_WHITE = "#E9EAF0"
TEXT_BLUE = "#3B82F0"

SHIELD = ("M50,6 C58,13 70,17 82,18 Q85,18.3 85,21.5 L85,48 C85,72 70,88 50,95 "
          "C30,88 15,72 15,48 L15,21.5 Q15,18.3 18,18 C30,17 42,13 50,6 Z")
SHIELD_LEFT = ("M50,6 C42,13 30,17 18,18 Q15,18.3 15,21.5 L15,48 C15,72 30,88 50,95 Z")
DISC = "M30,46 A20,20 0 1,0 70,46 A20,20 0 1,0 30,46 Z"
KEYHOLE = ("M50,35 A6,6 0 0,1 53.2,46.1 L55,56 Q55.3,57.5 53.8,57.5 L46.2,57.5 "
           "Q44.7,57.5 45,56 L46.8,46.1 A6,6 0 0,1 50,35 Z")

COLOR_LAYERS = [(GREEN_DARK, SHIELD), (GREEN_LIGHT, SHIELD_LEFT), (RED, DISC), (WHITE, KEYHOLE)]


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)


# ---------- SVG ----------
def svg_mark(transform=""):
    paths = "\n".join(f'    <path fill="{c}" d="{d}"/>' for c, d in COLOR_LAYERS)
    return f'  <g transform="{transform}">\n{paths}\n  </g>'


def svg_icon(size, shape):
    """Launcher-style icon: navy background (square, rounded square or circle) with the mark."""
    if shape == "circle":
        bg = f'<circle cx="50" cy="50" r="50" fill="{NAVY}"/>'
    elif shape == "rounded":
        bg = f'<rect width="100" height="100" rx="22" fill="{NAVY}"/>'
    else:
        bg = f'<rect width="100" height="100" fill="{NAVY}"/>'
    # Mark spans y 6..95 (89 units); scale it to ~66% of the icon height, centred.
    s = 0.66
    tx, ty = 50 - 50 * s, 50 - 50.5 * s
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 100 100">\n'
            f'  {bg}\n{svg_mark(f"translate({tx:.2f},{ty:.2f}) scale({s})")}\n</svg>\n')


def svg_mark_only(size):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 100 100">\n'
            f'{svg_mark()}\n</svg>\n')


def svg_logo():
    """Mark plus wordmark, on navy, in the style of the RouteDNS logo."""
    from PIL import ImageFont
    font = ImageFont.truetype("/usr/share/fonts/opentype/inter/Inter-Medium.otf", 150)
    w_route, w_vpn = font.getlength("Route"), font.getlength("VPN")
    x0 = 500 - (w_route + w_vpn) / 2
    x1 = x0 + w_route
    return f'''<svg xmlns="http://www.w3.org/2000/svg" width="1000" height="1000" viewBox="0 0 1000 1000">
  <rect width="1000" height="1000" fill="{NAVY}"/>
{svg_mark("translate(280,90) scale(4.4)")}
  <text x="{x0:.1f}" y="800" font-family="Inter" font-weight="500" font-size="150" fill="{TEXT_WHITE}">Route</text>
  <text x="{x1:.1f}" y="800" font-family="Inter" font-weight="500" font-size="150" fill="{TEXT_BLUE}">VPN</text>
</svg>
'''


# ---------- Android vector drawables ----------
def vd_paths(layers, indent="        "):
    out = []
    for color, d in layers:
        out.append(f'{indent}<path\n{indent}    android:fillColor="{color}"\n{indent}    android:pathData="{d}" />')
    return "\n".join(out)


def vd(width_dp, viewport, body, extra=""):
    return (f'<?xml version="1.0" encoding="utf-8"?>\n'
            f'<!-- RouteVPN mark. Generated from docs/brand/routevpn-mark.svg; keep them in step. -->\n'
            f'<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            f'    android:width="{width_dp}dp"\n    android:height="{width_dp}dp"{extra}\n'
            f'    android:viewportWidth="{viewport}"\n    android:viewportHeight="{viewport}">\n{body}\n</vector>\n')


def group(scale, tx, ty, inner):
    return (f'    <group\n        android:scaleX="{scale}"\n        android:scaleY="{scale}"\n'
            f'        android:translateX="{tx:.2f}"\n        android:translateY="{ty:.2f}">\n{inner}\n    </group>')


MONO = (f'        <path\n            android:fillColor="#FFFFFFFF"\n            android:fillType="evenOdd"\n'
        f'            android:pathData="{SHIELD} {KEYHOLE}" />')

# Empty tunnel list image (was the upstream "W"): full colour, no tint.
write(f"{RES}/drawable/ic_icon.xml", vd(200, 100, vd_paths(COLOR_LAYERS, "    ")))
# Quick Settings tile: one colour; the system tints it. Shield with the keyhole cut out.
write(f"{RES}/drawable/ic_tile.xml", vd(24, 100, MONO.replace("        ", "    ")))

# Adaptive icon (API 26+): 108dp canvas, 66dp safe zone. Mark height 89 units -> ~50dp, so the
# shield corners stay inside the safe zone circle.
s = 0.56
tx, ty = 54 - 50 * s, 54 - 50.5 * s
write(f"{RES}/drawable/ic_launcher_foreground.xml", vd(108, 108, group(s, tx, ty, vd_paths(COLOR_LAYERS))))
write(f"{RES}/drawable/ic_launcher_monochrome.xml", vd(108, 108, group(s, tx, ty, MONO)))
adaptive = ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
            '    <background android:drawable="@color/ic_launcher_background" />\n'
            '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
            '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
            '</adaptive-icon>\n')
write(f"{RES}/mipmap-anydpi-v26/ic_launcher.xml", adaptive)
write(f"{RES}/mipmap-anydpi-v26/ic_launcher_round.xml", adaptive)
write(f"{RES}/values/ic_launcher_background.xml",
      f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">{NAVY}</color>\n</resources>\n')

# Legacy PNG launcher icons (API 21-25).
for density, px in {"ldpi": 36, "mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
    cairosvg.svg2png(bytestring=svg_icon(px, "rounded").encode(), write_to=f"{RES}/mipmap-{density}/ic_launcher.png",
                     output_width=px, output_height=px)
    cairosvg.svg2png(bytestring=svg_icon(px, "circle").encode(), write_to=f"{RES}/mipmap-{density}/ic_launcher_round.png",
                     output_width=px, output_height=px)

# Brand sources.
write(f"{BRAND}/routevpn-mark.svg", svg_mark_only(512))
write(f"{BRAND}/routevpn-icon.svg", svg_icon(512, "square"))
write(f"{BRAND}/routevpn-logo.svg", svg_logo())
cairosvg.svg2png(bytestring=svg_icon(512, "square").encode(), write_to=f"{BRAND}/routevpn-icon-512.png",
                 output_width=512, output_height=512)
cairosvg.svg2png(bytestring=svg_logo().encode(), write_to=f"{BRAND}/routevpn-logo.png",
                 output_width=1000, output_height=1000)
print("ok")
