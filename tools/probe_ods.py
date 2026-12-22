import json,urllib.request,urllib.parse
UA={"User-Agent":"CarteRando-probe/1.0"}
def j(u,t=40): return json.loads(urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=t).read())
C=[("https://data.eurelien.fr","pdipr",48.446,1.489),("https://data.eurelien.fr","eure-et-loir-randonnees",48.446,1.489),
("https://data.haute-garonne.fr","itineraires-promenades-randonnees-haute-garonne",43.60,1.44),("https://opendata.doubs.fr","sentiers-pdipr",47.24,6.02),
("https://opendata.hauts-de-seine.fr","plan-departemental-des-itineraires-de-promenade-et-de-randonnee-pdipr",48.85,2.23),
("https://opendata.clermontmetropole.eu","les_circuits_des_itineraires_de_promenade_conseil-dep-63-kml-vcf",45.78,3.08),
("https://opendata.clermontmetropole.eu","21-circuits-de-randonnee-la-metro-en-balade",45.78,3.08),
("https://data.mulhouse-alsace.fr","m2a_les-circuits-de-randonnees-pedestres_m2a",47.75,7.34),("https://data.capatlantique.fr","244400610_circuits-rando",47.29,-2.39),
("https://data.saintnazaireagglo.fr","244400644_circuits_rando_carene",47.27,-2.21),("https://data.tours-metropole.fr","circuit-de-randonnee-pedestre",47.39,0.69)]
for base,ds,lat,lon in C:
    print("\n=====",base,ds)
    try:
        m=j(f"{base}/api/explore/v2.1/catalog/datasets/{ds}")
        f=[(x["name"],x["type"]) for x in m.get("fields",[])]
        print(" champs:",f[:30])
        geo=[n for n,t in f if t=="geo_point_2d"]; shp=[n for n,t in f if t=="geo_shape"]
        r=j(f"{base}/api/explore/v2.1/catalog/datasets/{ds}/records?limit=2")
        print(" total:",r.get("total_count"))
        for rec in r.get("results",[])[:1]:
            print(" exemple:",{k:(str(v)[:60]) for k,v in rec.items()})
        if geo:
            w=urllib.parse.quote(f"within_distance({geo[0]}, geom'POINT({lon} {lat})', 15km)")
            g=j(f"{base}/api/explore/v2.1/catalog/datasets/{ds}/exports/geojson?where={w}&limit=200",60)
            fs=g.get("features",[])
            print(f" geojson ≤15 km: {len(fs)} ; géométries: {set(x['geometry']['type'] for x in fs if x.get('geometry'))}")
            if fs: print("  props:",{k:str(v)[:40] for k,v in fs[0]['properties'].items()})
    except Exception as e: print(" ERREUR",e)
