"""Erzeugt das Symbol der .exe aus dem Tray-Symbol: python make_icon.py ziel.ico"""

import sys

from wlan_bruecke import create_tray_image

create_tray_image().save(sys.argv[1], sizes=[(16, 16), (32, 32), (48, 48), (64, 64)])
