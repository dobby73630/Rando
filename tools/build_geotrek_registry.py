#!/usr/bin/env python3
"""Recense les API Geotrek v2 publiques (France) et calcule leur emprise.
Découverte : certificats TLS publics (crt.sh) + liste de départ connue."""
import json,re,sys,time,urllib.request,concurrent.futures as cf
UA={"User-Agent":"CarteRando-registry/1.0 (github.com/dobby73630/rando)"}
def jget(u,t=30):
    r=urllib.request.Request(u,headers=UA)
    with urllib.request.urlopen(r,timeout=t) as f: return json.loads(f.read())
hosts=set(["geotrek-admin.ecrins-parcnational.fr","geotrek.parcdesbauges.com","adminpnrgca.openig.org"])
for pat in ["%geotrek%","%.openig.org","admin%rando%","%rando%admin%","%admin%geotrek%"]:
    for attempt in range(3):
        try:
            d=jget("https://crt.sh/?q="+urllib.parse.quote(pat) if False else "https://crt.sh/?output=json&q="+pat.replace('%','%25'),t=120)
            n=0
            for c in d:
                for h in c.get("name_value","").split("\n"):
                    h=h.strip().lower().lstrip("*.")
                    if h and "." in h: hosts.add(h); n+=1
            print(f"crt.sh {pat}: {n} noms",flush=True); break
        except Exception as e:
            print(f"crt.sh {pat} essai {attempt}: {e}",flush=True); time.sleep(5)
hosts={h for h in hosts if not h.endswith(("makina-corpus.net","makina-corpus.com"))}
print("hôtes candidats:",len(hosts),flush=True)
def test(h):
    for base in (f"https://{h}/api/v2",):
        try:
            d=jget(f"{base}/trek/?page_size=1&fields=id",t=15)
            if "count" in d: return (h,base,d["count"])
        except Exception: pass
    return None
ok=[]
with cf.ThreadPoolExecutor(24) as ex:
    for r in ex.map(test,sorted(hosts)):
        if r: ok.append(r); print("API",r,flush=True)
print("API publiques:",len(ok),flush=True)
reg=[]
def extent(r):
    h,base,count=r
    try:
        pts=[];url=f"{base}/trek/?page_size=500&fields=id,departure_geom,practice&language=fr"
        while url and len(pts)<5000:
            d=jget(url,t=60)
            for t in d["results"]:
                g=t.get("departure_geom")
                if g: pts.append(g[:2])
            url=d.get("next")
        if not pts: return None
        xs=[p[0] for p in pts]; ys=[p[1] for p in pts]
        try: name=jget(f"{base}/structure/",t=15)["results"][0]["name"]
        except Exception: name=h
        return {"api":base,"name":name,"count":count,"bbox":[round(min(xs),3),round(min(ys),3),round(max(xs),3),round(max(ys),3)]}
    except Exception as e:
        print("emprise ERR",h,e); return None
with cf.ThreadPoolExecutor(8) as ex:
    for e in ex.map(extent,ok):
        if e: reg.append(e)
reg.sort(key=lambda e:-e["count"])
tot=0
for e in reg:
    tot+=e["count"]; print(f"{e['count']:5d} | {e['name'][:50]:50} | {e['bbox']} | {e['api']}")
print("TOTAL itinéraires:",tot,"instances:",len(reg))
json.dump({"generated":time.strftime("%Y-%m-%d"),"instances":reg},open("geotrek_registry.json","w"),ensure_ascii=False,indent=1)
