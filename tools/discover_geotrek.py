#!/usr/bin/env python3
"""Découverte large des API Geotrek publiques : portails connus + devinettes + crt.sh. Imprime le registre."""
import json,re,time,urllib.request,urllib.parse,concurrent.futures as cf
UA={"User-Agent":"CarteRando-registry/1.0 (github.com/dobby73630/rando)"}
def get(u,t=15):
    with urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=t) as f: return f.read()
def jget(u,t=15): return json.loads(get(u,t))
FRONTS="""rando.mercantour.eu rando.parc-du-vercors.fr rando-perche.fr destination.cevennes-parcnational.fr rando.loire-atlantique.fr
rando-champagne-ardenne.com rando.vanoise.com rando.gard.fr cheminsdesparcs.fr www.grand-tour-ecrins.fr rando.guadeloupe-parcnational.fr
randotectec.reunion-parcnational.fr rando.portcros-parcnational.fr www.explore-doubs.fr www.jura-outdoor.com www.escapade62.fr
www.alpesrando.net rando.pyrenees-parcnational.fr rando.parc-oise-paysdefrance.fr rando.parc-haut-languedoc.fr rando.parc-grands-causses.fr
rando.ecrins-parcnational.fr rando.parcdesbauges.com rando.hautespyrenees.fr rando.aude.fr rando.lozere.fr rando.aveyron.com
rando.parcduverdon.fr rando.pnrpaca.org rando.baronnies-provencales.fr rando.parcduluberon.fr rando.pnr-queyras.fr rando.parc-pilat.fr
rando.parc-monts-ardeche.fr rando.parc-millevaches.fr rando.parc-livradois-forez.org rando.parc-volcans-auvergne.com rando.parc-chartreuse.net
rando.parc-ballons-vosges.fr rando.parc-vosges-nord.fr rando.pnr-armorique.fr rando.parc-marais-poitevin.fr rando.parc-landes-de-gascogne.fr
rando.pnr-perigord-limousin.fr rando.parc-causses-du-quercy.fr rando.parc-pyrenees-ariegeoises.fr rando.parc-pyrenees-catalanes.fr
rando.parc-camargue.fr rando.parc-alpilles.fr rando.pnr-sainte-baume.fr rando.parc-ventoux.fr rando.parc-belledonne.fr rando.parc-du-morvan.org
rando.parc-vexin-francais.fr rando.parc-chevreuse.fr rando.parc-gatinais-francais.fr rando.parc-haute-vallee-chevreuse.fr rando.parcs-naturels-regionaux.fr
rando.departement06.fr rando.var.fr rando.isere.fr rando.hautes-alpes.fr rando.alpes-haute-provence.fr rando.drome.fr rando.ardeche.fr
rando.haute-loire.fr rando.correze.fr rando.cantal.fr rando.puy-de-dome.fr rando.ain.fr rando.haute-savoie.fr rando.savoie.fr
rando.pyrenees-orientales.fr rando.herault.fr rando.tarn.fr rando.gers.fr rando.ariege.fr rando.lot.fr rando.tarn-et-garonne.fr
rando.calvados.fr rando.manche.fr rando.orne.fr rando.seine-maritime.fr rando.eure.fr rando.finistere.fr rando.morbihan.fr rando.cotesdarmor.fr
rando.vendee.fr rando.sarthe.fr rando.mayenne.fr rando.maine-et-loire.fr rando.loiret.fr rando.cher.fr rando.indre.fr rando.vosges.fr
rando.moselle.fr rando.alsace.fr rando.doubs.fr rando.jura.fr rando.haute-saone.fr rando.cote-dor.fr rando.yonne.fr rando.nievre.fr
rando.saone-et-loire.fr rando.allier.fr rando.creuse.fr rando.haute-vienne.fr rando.dordogne.fr rando.gironde.fr rando.landes.fr
rando.pyrenees-atlantiques.fr rando.charente.fr rando.vienne.fr rando.deux-sevres.fr rando.oise.fr rando.aisne.fr rando.somme.fr
rando.nord.fr rando.pasdecalais.fr rando.ardennes.fr rando.marne.fr rando.aube.fr rando.haute-marne.fr rando.meuse.fr
rando.seine-et-marne.fr rando.essonne.fr rando.yvelines.fr rando.val-d-oise.fr rando.corse.fr rando.isere-tourisme.com
www.rando-occitanie.fr rando.occitanie.fr rando.auvergnerhonealpes.fr rando.bretagne.bzh rando.normandie.fr rando.grandest.fr
rando.piau-engaly.com rando.ccpvg.fr rando.cc-acvi.com rando.parc-naturel-aubrac.fr rando.cc-pyreneeshautgaronnaises.fr""".split()
hosts=set()
def front(f):
    out=set()
    for scheme in ("https://",):
        try:
            h=get(scheme+f,12).decode("utf-8","ignore")
        except Exception: return f,None,out
        for m in re.findall(r'https?://[a-zA-Z0-9.\-]+(?:/[a-zA-Z0-9_\-]+)*?/api(?:/v2)?',h): out.add(re.match(r'https?://[^/]+',m).group(0))
        for m in re.findall(r'https?://([a-zA-Z0-9.\-]*(?:geotrek|admin)[a-zA-Z0-9.\-]*)',h): out.add("https://"+m)
        return f,True,out
    return f,None,out
with cf.ThreadPoolExecutor(32) as ex:
    for f,ok,out in ex.map(front,FRONTS):
        if ok: print("portail",f,"→",sorted(out)[:6],flush=True)
        hosts|=out
        base=f.split(".",1)[1] if f.count(".")>=2 else f
        for p in ("geotrek-admin.","admin.","geotrek.","admin-rando.","rando-admin.","gtadmin.","admin-geotrek."): hosts.add("https://"+p+base)
for pat in ["%geotrek%","%.openig.org"]:
    for k in range(3):
        try:
            d=jget("https://crt.sh/?output=json&q="+pat.replace('%','%25'),90)
            for c in d:
                for n in c.get("name_value","").split("\n"):
                    n=n.strip().lower().lstrip("*.")
                    if n: hosts.add("https://"+n)
            print("crt.sh",pat,"ok",flush=True); break
        except Exception as e: print("crt.sh",pat,e); time.sleep(5)
for h in ["https://geotrek-admin.ecrins-parcnational.fr","https://geotrek.parcdesbauges.com","https://admin-pnrgca.openig.org","https://geotrek65admin.openig.org","https://admin-cd11.openig.org","https://admin48.openig.org","https://admin-ccphg.openig.org"]: hosts.add(h)
hosts={h.rstrip("/") for h in hosts if not h.endswith(("makina-corpus.com","makina-corpus.net")) or "aggregator" in h or "geotrek-" in h}
print("hôtes à tester:",len(hosts),flush=True)
def test(h):
    try:
        d=jget(h+"/api/v2/trek/?page_size=1&fields=id",12)
        if "count" in d: return h,d["count"]
    except Exception: pass
    return None
ok=[r for r in cf.ThreadPoolExecutor(48).map(test,sorted(hosts)) if r]
print("API publiques:",len(ok),flush=True)
def extent(r):
    h,count=r; pts=[]; url=f"{h}/api/v2/trek/?page_size=500&fields=departure_geom"
    try:
        while url and len(pts)<6000:
            d=jget(url,40); pts+=[t["departure_geom"] for t in d["results"] if t.get("departure_geom")]; url=d.get("next")
        try: name=jget(h+"/api/v2/structure/",10)["results"][0]["name"]
        except Exception: name=h
        xs=[p[0] for p in pts]; ys=[p[1] for p in pts]
        return {"api":h+"/api/v2","name":name,"count":count,"bbox":[round(min(xs),3),round(min(ys),3),round(max(xs),3),round(max(ys),3)]} if pts else None
    except Exception as e: print("emprise",h,e); return None
reg=[e for e in cf.ThreadPoolExecutor(12).map(extent,ok) if e]
# dédoublonne (même API servie sous deux noms)
seen={}; 
for e in sorted(reg,key=lambda e:-e["count"]):
    k=(e["count"],tuple(e["bbox"]))
    if k not in seen: seen[k]=e
reg=list(seen.values())
tot=0
for e in reg: tot+=e["count"]; print(f"{e['count']:5d} | {e['name'][:45]:45} | {e['bbox']} | {e['api']}")
print("TOTAL",tot,"instances",len(reg))
print("JSON="+json.dumps(reg,ensure_ascii=False))
