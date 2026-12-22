import json,urllib.request,urllib.parse
UA={"User-Agent":"CarteRando-probe/1.0"}
def j(u): return json.loads(urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=60).read())
seen={}
for q in ["schema=PnX-SI/schema_randonnee","q=itin%C3%A9raires%20randonn%C3%A9e%20geojson","q=sentiers%20de%20randonn%C3%A9e","q=circuits%20randonn%C3%A9e","q=PDIPR"]:
    for page in (1,2,3):
        try: d=j(f"https://www.data.gouv.fr/api/1/datasets/?{q}&page_size=50&page={page}")
        except Exception as e: print(q,e); break
        for ds in d.get("data",[]):
            if ds["id"] in seen: continue
            res=[r for r in ds.get("resources",[]) if (r.get("format") or "").lower() in ("geojson","json","gpx","zip","kml","shp","csv")]
            seen[ds["id"]]=1
            geo=[(r.get("format"),round((r.get("filesize") or 0)/1e6,1),r.get("url")) for r in res][:4]
            if geo: print(f"* {ds['title'][:70]} | {(ds.get('organization') or {}).get('name','')[:40]} | {ds.get('license')} | maj {ds.get('last_update','')[:10]}\n    {geo}")
        if not d.get("next_page"): break
print("total jeux vus",len(seen))
