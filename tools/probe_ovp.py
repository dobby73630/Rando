import urllib.request,urllib.parse,time
types="path|footway|track|bridleway|steps|pedestrian|cycleway|living_street|residential|service|unclassified|tertiary|secondary|primary"
q='[out:json][timeout:90];way["highway"~"^(%s)$"](around:95,48.87380,2.29500,48.86560,2.32120);out body qt;>;out skel qt;'%types
for s in ["https://overpass-api.de/api/interpreter","https://overpass.private.coffee/api/interpreter","https://overpass.kumi.systems/api/interpreter","https://maps.mail.ru/osm/tools/overpass/api/interpreter"]:
    for method in ["POST","GET"]:
        t=time.time()
        try:
            if method=="POST":
                r=urllib.request.Request(s,data=("data="+urllib.parse.quote(q)).encode(),headers={"User-Agent":"CarteRando/1.0 (Android; contact via GitHub dobby73630/rando)","Content-Type":"application/x-www-form-urlencoded"})
            else:
                r=urllib.request.Request(s+"?data="+urllib.parse.quote(q),headers={"User-Agent":"CarteRando/1.0 (Android; contact via GitHub dobby73630/rando)"})
            b=urllib.request.urlopen(r,timeout=120).read()
            print(s,method,"OK",len(b),"octets",round(time.time()-t,1),"s",b[:120])
        except Exception as e:
            print(s,method,"ERREUR",e,round(time.time()-t,1),"s", getattr(e,'read',lambda:b'')()[:200])
