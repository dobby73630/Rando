#!/bin/bash
# Vérification visuelle de l'écran de recherche dans un émulateur (captures dans shots/)
set -x
APK=$(ls app/build/outputs/apk/release/*.apk | head -1)
adb shell settings put global hide_error_dialogs 1
adb shell settings put global anr_show_background 0
sleep 60   # laisse le système finir de démarrer
adb install -r -g "$APK"
adb shell settings put system font_scale ${FONT:-1.3}
adb shell settings put secure location_mode 3
adb emu geo fix 6.14 45.60
mkdir -p shots
shot() { dismiss; sleep 1; adb exec-out screencap -p > "shots/$1.png"; }
pos_text() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  python3 - "$1" <<'PY'
import re,sys
x=open('/tmp/ui.xml',encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    import html
    if sys.argv[1].lower() in html.unescape(m.group(1)).replace('\xa0',' ').replace('\u202f',' ').lower():
        a,b,c,d=map(int,m.groups()[1:]); print((a+c)//2,(b+d)//2); break
PY
}
pos_desc() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  python3 - "$1" <<'PY'
import re,sys
x=open('/tmp/ui.xml',encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    import html
    if sys.argv[1].lower() in html.unescape(m.group(1)).replace('\xa0',' ').replace('\u202f',' ').lower():
        a,b,c,d=map(int,m.groups()[1:]); print((a+c)//2,(b+d)//2); break
PY
}
find_tap() {   # remonte en haut de la liste, puis la fait défiler jusqu'à trouver $1
  for k in 1 2 3 4; do adb shell input swipe 540 1500 540 2100 300; sleep 1; done
  for k in 1 2 3 4 5 6 7 8; do
    p=$(pos_text "$1"); if [ -n "$p" ]; then adb shell input tap $p; echo "find_tap '$1' -> $p"; return 0; fi
    adb shell input swipe 540 2000 540 1500 400; sleep 2
  done; echo "find_tap '$1' : introuvable"; return 1
}
tap_exact() {  # touche l'élément dont le texte est exactement $1
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  xy=$(python3 - "$1" <<'PY'
import re,sys
x=open('/tmp/ui.xml',encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    import html
    t=html.unescape(m.group(1)).strip()
    if t==sys.argv[1] or (t.endswith(sys.argv[1]) and len(t)<=len(sys.argv[1])+3):
        a,b,c,d=map(int,m.groups()[1:]); print((a+c)//2,(b+d)//2); break
PY
)
  echo "tap exact '$1' -> $xy"; [ -n "$xy" ] && adb shell input tap $xy
}
tap_text() {   # touche le 1er élément dont le texte contient $1
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  xy=$(python3 - "$1" <<'PY'
import re,sys
x=open('/tmp/ui.xml',encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    import html
    if sys.argv[1].lower() in html.unescape(m.group(1)).replace('\xa0',' ').replace('\u202f',' ').lower():
        a,b,c,d=map(int,m.groups()[1:]); print((a+c)//2,(b+d)//2); break
PY
)
  echo "tap '$1' -> $xy"; [ -n "$xy" ] && adb shell input tap $xy
}
dismiss() {  # ferme une éventuelle fenêtre « ne répond pas » du système
  for k in 1 2 3; do
    p=$(pos_text "isn't responding"); [ -z "$p" ] && return
    w=$(pos_text "Wait"); [ -n "$w" ] && adb shell input tap $w; sleep 2
  done
}
adb logcat -c
adb shell am start -n fr.cedric.rando/.MainActivity --es open discover --ed lat 45.60 --ed lon 6.14 --es label "Sainte-Reine"
sleep 6;  shot 01_chargement
sleep 30; shot 02_resultats
adb shell input swipe 540 900 250 450 700;  sleep 4; shot 03_carte_glissee_haut
adb shell input swipe 400 700 900 1150 700; sleep 4; shot 04_carte_glissee_bas
adb shell input swipe 540 2050 540 1250 600; sleep 2; shot 05_liste_defilee
pos=$(pos_text "Pertinence"); y=${pos#* }
[ -n "$pos" ] && adb shell input swipe 1000 $y 100 $y 300 && sleep 1 && adb shell input swipe 1000 $y 100 $y 300; sleep 2
tap_text "Filtres"; sleep 2; shot 06_filtres
tap_text "Filtres"; sleep 1
[ -n "$pos" ] && adb shell input swipe 100 $y 1000 $y 300 && sleep 1 && adb shell input swipe 100 $y 1000 $y 300; sleep 2
tap_text "Agrandir la liste"; sleep 2; shot 07_liste_agrandie
tap_text "Voir la carte"; sleep 2
h=$(pos_desc "Poignée"); echo "poignée: $h"
[ -n "$h" ] && adb shell input swipe ${h% *} ${h#* } ${h% *} 2150 500; sleep 3; shot 07b_panneau_reduit
h=$(pos_desc "Poignée"); [ -n "$h" ] && adb shell input swipe ${h% *} ${h#* } ${h% *} 250 600; sleep 3; shot 07c_panneau_plein
h=$(pos_desc "Poignée"); [ -n "$h" ] && adb shell input swipe ${h% *} ${h#* } ${h% *} 1300 500; sleep 3; shot 07d_panneau_moitie
tap_text "Idées"; sleep 3; shot 08_idees
tap_text "Randos"; sleep 2
find_tap "Parc naturel"; sleep 15; shot 09_fiche
adb shell input swipe 540 500 250 300 600; sleep 4; shot 10_fiche_carte_glissee
adb shell input swipe 540 1900 540 1300 500; sleep 2; shot 10b_fiche_defilee
adb shell input keyevent KEYCODE_BACK; sleep 4; shot 11_retour_liste
tap_text "Idées"; sleep 2; tap_text "Sommet"; sleep 25; shot 12_fiche_idee
tap_text "Planifier"; sleep 8; shot 12b_planificateur
adb shell input swipe 540 900 250 500 600; sleep 3; shot 12c_planif_carte_glissee
adb shell input keyevent KEYCODE_BACK; sleep 3
adb shell am start -n fr.cedric.rando/.MainActivity --es open discover --ed lat 48.073 --ed lon 6.878 --es label "Gérardmer"
sleep 30; shot 13_gerardmer
# ---- homonymes + déplacer la zone
tap_text "Autour de"; sleep 1; adb shell input text "Sainte-Reine"; sleep 1; adb shell input keyevent 66; sleep 6
adb shell input keyevent KEYCODE_BACK; sleep 1; shot 14_homonymes
tap_text "Savoie"; sleep 30; shot 15_sainte_reine_savoie
adb shell input swipe 700 900 300 700 700; sleep 3; shot 16_carte_deplacee
tap_text "Chercher ici"; sleep 30; shot 17_chercher_ici
adb shell input swipe 540 850 541 851 1500; sleep 30; shot 18_appui_long

# ---- lacs de Forclaz (Camptocamp) : liste, filtre Lacs, fiche avec tracé calculé
adb shell am start -n fr.cedric.rando/.MainActivity --es open discover --ed lat 45.6578 --ed lon 6.7039 --es label Forclaz
sleep 40; shot 26_forclaz
pos=$(pos_text "Pertinence"); y=${pos#* }
[ -n "$pos" ] && adb shell input swipe 1000 $y 300 $y 300; sleep 2
tap_exact "Lacs"; sleep 2; shot 27_forclaz_filtre_lacs
find_tap "Lacs de Forclaz" && { sleep 25; shot 28_forclaz_fiche; adb shell input swipe 540 1900 540 1400 400; sleep 2; shot 28b_forclaz_fiche_bas; adb shell input keyevent KEYCODE_BACK; sleep 3; }
find_tap "Combe Neuve" && { sleep 25; adb shell input swipe 540 1900 540 1400 400; sleep 2; shot 29_combe_neuve_ecart; adb shell input keyevent KEYCODE_BACK; sleep 3; }
tap_exact "Lacs"; sleep 1

# ---- plaine : données ouvertes de Tours Métropole
adb shell am start -n fr.cedric.rando/.MainActivity --es open discover --ed lat 47.39 --ed lon 0.69 --es label Tours
sleep 35; shot 30_tours
find_tap "Tours Métropole" && { sleep 12; shot 31_tours_fiche; adb shell input keyevent KEYCODE_BACK; sleep 3; }
# ---- relance : affichage instantané depuis le cache
adb shell am force-stop fr.cedric.rando; sleep 1
adb shell am start -n fr.cedric.rando/.MainActivity --es open discover --ed lat 47.39 --ed lon 0.69 --es label Tours
sleep 4; shot 32_tours_cache_4s

# ---- écran Partage : saisie, enregistrement automatique, SMS de test
adb shell am force-stop fr.cedric.rando; sleep 2
adb shell am start -n fr.cedric.rando/.MainActivity; sleep 20; shot 19_demarrage_appli
tap_text "Itinéraires"; sleep 3; shot 24_onglet_itineraires
pos=$(pos_text "Mont Colombier"); [ -n "$pos" ] && { tap_exact "⌚"; sleep 6; shot 24b_envoi_montre; adb shell input swipe 540 1900 540 1100 400; sleep 2; shot 24c_envoi_montre_bas
  tap_text "Itinéraire seul"; sleep 2; shot 24d_envoi_mode_seul; tap_exact "Envoyer"; sleep 24; shot 24e_envoi_resultat
  tap_exact "Fermer"; sleep 2; shot 24f_carte_badge; }
# itinéraires : section « Déjà faits »
adb shell am force-stop fr.cedric.rando; adb shell am start -n fr.cedric.rando/.MainActivity --es uitest done; sleep 6
tap_exact "Itinéraires"; sleep 3; shot 24g_itineraires_sections
tap_text "Afficher"; sleep 2; shot 24h_deja_faits
tap_text "Masquer"; sleep 1
tap_text "Randos"; sleep 3; shot 25_onglet_randos
tap_text "Partage"; sleep 3
tap_text "Ton prénom"; sleep 1; adb shell input text "Cedric"; sleep 1
tap_text "Numéro"; sleep 1; adb shell input text "0612345678"; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 1
shot 20_partage_saisi
tap_text "Itinéraires"; sleep 2; tap_text "Partage"; sleep 2; shot 21_partage_retour
tap_text "SMS de test"; sleep 4; shot 22_partage_test
adb shell am force-stop fr.cedric.rando; sleep 1; adb shell am start -n fr.cedric.rando/.MainActivity; sleep 6
tap_text "Partage"; sleep 2; shot 23_partage_apres_redemarrage
# ---- historique : fiche détaillée d'une rando, correction de trace, appli réduite puis rouverte
adb shell am force-stop fr.cedric.rando
adb shell am start -n fr.cedric.rando/.MainActivity --es uitest hike; sleep 8
tap_exact "Randos"; sleep 4; shot 40_randos_liste
tap_text "Champs-"; sleep 10; shot 41_fiche_rando
p=$(pos_text "Vitesse moy"); echo "metrics $p"
adb shell input swipe 540 1900 540 1200 500; sleep 2; shot 42_fiche_courbes
p=$(pos_text "Glisse le doigt"); if [ -n "$p" ]; then y=$(( ${p#* } + 260 )); adb shell input swipe 200 $y 800 $y 1500; sleep 2; shot 43_fiche_curseur; fi
adb shell input swipe 540 1900 540 900 500; sleep 2; shot 44_fiche_km
adb shell input swipe 540 1900 540 900 500; sleep 2; shot 45_fiche_zones
tap_text "Vitesse"; sleep 3; shot 46_fiche_carte_vitesse
adb shell input tap 1020 200; sleep 2; shot 47_menu
tap_text "Recaler l'altitude"; sleep 20; shot 47b_altitude_recalee
adb shell input tap 1020 200; sleep 2
tap_text "Corriger la trace"; sleep 45; shot 48_correction
p=$(pos_text "Écart maximal"); if [ -n "$p" ]; then y=$(( ${p#* } + 90 )); adb shell input swipe 300 $y 800 $y 800; sleep 15; shot 49_correction_curseur; fi
adb shell input keyevent KEYCODE_HOME; sleep 5
adb shell am kill fr.cedric.rando; sleep 3
adb shell pidof fr.cedric.rando || echo "processus bien arrêté"
adb shell am start -n fr.cedric.rando/.MainActivity; sleep 20; shot 50_retour_apres_reduction
tap_exact "Enregistrer"; sleep 6; shot 51_apres_enregistrer

adb logcat -d -b crash > shots/crash.txt
adb logcat -d | grep -iE "AndroidRuntime|FATAL|fr.cedric.rando" | tail -100 > shots/logcat.txt
ls -la shots
