# RouteVPN brand assets

The RouteVPN mark follows the RouteDNS logo: a green shield with a red disc (the colours of the
Bangladesh flag) on navy. RouteVPN adds a white keyhole in the disc for a private, secured connection.

| File | Use |
|---|---|
| `routevpn-mark.svg` | The mark alone, transparent background |
| `routevpn-icon.svg`, `routevpn-icon-512.png` | App icon on navy, square (Google Play icon: 512 × 512) |
| `routevpn-logo.svg`, `routevpn-logo.png` | Mark with the wordmark ("Route" white, "VPN" blue, Inter Medium) |

## Colours

| Name | Hex |
|---|---|
| Navy (background) | `#15212F` |
| Shield, light half | `#3B7E5F` |
| Shield, dark half | `#2A5E4D` |
| Disc | `#D64E58` |
| Keyhole | `#FFFFFF` |
| Wordmark "Route" | `#E9EAF0` |
| Wordmark "VPN" | `#3B82F0` |

## In the app

| Resource | What it is |
|---|---|
| `mipmap-anydpi-v26/ic_launcher*.xml` | Adaptive launcher icon (Android 8+): navy background, the mark as foreground, a one-colour layer for themed icons (Android 13+) |
| `mipmap-*/ic_launcher*.png` | Launcher icons for Android 5–7 (rounded square and round) |
| `drawable/ic_launcher_foreground.xml`, `drawable/ic_launcher_monochrome.xml` | Layers of the adaptive icon |
| `drawable/ic_icon.xml` | Full-colour mark: empty tunnel list and the version entry in Settings |
| `drawable/ic_tile.xml` | Quick Settings tile: one-colour shield with the keyhole cut out |

All of them are drawn from the same paths (a 100 × 100 design box) by
[`tools/generate_icons.py`](tools/generate_icons.py). To change the mark or a colour, edit the script
and regenerate every file (needs `pip install cairosvg` and the Inter font for the wordmark):

```bash
python3 docs/brand/tools/generate_icons.py .
```
