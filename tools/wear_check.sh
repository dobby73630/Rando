#!/bin/bash
# Vérification visuelle de l'appli montre dans un émulateur Wear OS rond (captures dans wshots/)
set -x
APK=wear/build/outputs/apk/release/wear-release.apk
mkdir -p wshots
sleep 50
adb install -r -g "$APK" || adb install -r "$APK"
for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION BODY_SENSORS POST_NOTIFICATIONS; do adb shell pm grant fr.cedric.rando android.permission.$p 2>/dev/null; done
adb shell settings put secure location_mode 3
adb emu geo fix 6.048 45.66 1200
adb shell wm size; adb shell wm density
read W H <<<$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1 | tr x ' ')
cx=$((W/2)); cy=$((H/2))
shot() { sleep 1; adb exec-out screencap -p > "wshots/$1.png"; }
tap_text() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  xy=$(python3 - "$1" <<'PY'
import re,sys,html
x=open('/tmp/ui.xml',encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    if sys.argv[1].lower() in html.unescape(m.group(1)).replace('\xa0',' ').replace('\u202f',' ').lower():
        a,b,c,d=map(int,m.groups()[1:]); print((a+c)//2,(b+d)//2); break
PY
)
  echo "tap '$1' -> $xy"; [ -n "$xy" ] && adb shell input tap $xy
}
up()   { adb shell input swipe $cx $((H*88/100)) $cx $((H*30/100)) 150; sleep 2; }
down() { adb shell input swipe $cx $((H/4)) $cx $((H*3/4)) 200; sleep 2; }
adb logcat -c
back() { adb shell input keyevent KEYCODE_BACK; sleep 2; }
# 1. accueil vide puis rempli (3 tuiles)
adb shell am start -n fr.cedric.rando/.wear.MainActivity; sleep 8; shot 01_accueil_vide
adb shell am force-stop fr.cedric.rando
adb shell am start -n fr.cedric.rando/.wear.MainActivity --es uitest course; sleep 8; shot 02_accueil
# mes randos
tap_text "Mes randos"; sleep 3; shot 03_mes_randos
tap_text "Boucle depuis"; sleep 3; shot 04_detail_rando
adb shell input swipe $cx $((H*3/4)) $cx $((H/4)) 300; sleep 2; shot 04b_detail_rando_bas
back; back; sleep 1; shot 04c_retour_accueil
# réglages
tap_text "Réglages"; sleep 3; shot 05_reglages
tap_text "GPS :"; sleep 2; shot 05b_gps_economie
tap_text "GPS :"; sleep 1; tap_text "GPS :"; sleep 1
back
# itinéraires
tap_text "Itinéraires"; sleep 3; shot 06a_itineraires
tap_text "Boucle du Revard"; sleep 12; shot 06_carte
adb shell input tap $cx $cy; sleep 2; shot 07_carte_commandes
sleep 6; up; shot 08_page_donnees
up; shot 09_page_montees
up; shot 10_page_a_venir
down; down; down; sleep 2
# 3. demande « Tout va bien ? »
adb shell am force-stop fr.cedric.rando; adb shell am start -n fr.cedric.rando/.wear.MainActivity --es uitest prompt; sleep 9; shot 11_tout_va_bien
adb shell am force-stop fr.cedric.rando; adb shell am start -n fr.cedric.rando/.wear.MainActivity --es uitest prompt-sent; sleep 9; shot 12_alerte_envoyee
adb shell input tap $cx $((H*56/100)); sleep 3; shot 13_apres_oui
# 4. résumé de fin de rando
adb shell am force-stop fr.cedric.rando; adb shell am start -n fr.cedric.rando/.wear.MainActivity --es uitest summary
sleep 5; shot 14_resume
adb shell input swipe $cx $((H*3/4)) $cx $((H/4)) 400; sleep 2; shot 15_resume_bas
# 5. tuile (hors rando)
adb shell am force-stop fr.cedric.rando
adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile --ecn component fr.cedric.rando/.wear.RandoTile
sleep 2
adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SYSUI --es operation show-tile --ei index 0
sleep 6; shot 16_tuile
adb logcat -d -b crash > wshots/crash.txt
adb logcat -d | grep -iE "AndroidRuntime|FATAL|fr.cedric.rando|Tile" | tail -120 > wshots/logcat.txt
ls -la wshots
