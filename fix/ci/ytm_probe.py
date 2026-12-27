#!/usr/bin/env python3
"""SimpMusic Fix CI probe: the same YouTube Music search the app's matcher uses (WEB_REMIX,
songs filter EgWKAQIIAWoKEAkQBRAKEAMQBA==, videos filter), printed raw, and written as TSV rows
(query, title, artists, album, videoType, seconds, fromVideos) parsed like core's SearchPage.toYTItem
(artists = odd elements of the first ' • ' group of flex column 1) for fix/ci/RecognizeMatchCheck.kt."""
import json, sys, urllib.request

SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="
VIDEOS = "EgWKAQIQAWoKEAkQChAFEAMQBA=="
QUERIES = sys.argv[2:] or ["Amiga Mía Alejandro Sanz", "Aprendiz Alejandro Sanz", "Aprendiz"]
out = open(sys.argv[1] if len(sys.argv) > 1 else "ytm.tsv", "w")

def search(q, params, hl="en", gl="US"):
    body = {"context": {"client": {"clientName": "WEB_REMIX", "clientVersion": "1.20250101.01.00", "hl": hl, "gl": gl}},
            "query": q, "params": params}
    req = urllib.request.Request("https://music.youtube.com/youtubei/v1/search?prettyPrint=false", json.dumps(body).encode(),
                                 {"Content-Type": "application/json", "Origin": "https://music.youtube.com",
                                  "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"})
    return json.load(urllib.request.urlopen(req, timeout=20))

def groups(runs):
    g, cur = [], []
    for r in runs:
        if r.get("text") == " • ":
            g.append(cur); cur = []
        else:
            cur.append(r)
    g.append(cur)
    return g

def secs(t):
    try:
        p = [int(x) for x in t.split(":")]
        s = 0
        for x in p: s = s * 60 + x
        return s
    except Exception:
        return 0

for q in QUERIES:
    for name, params in (("songs", SONGS), ("videos", VIDEOS)):
        try:
            d = search(q, params)
        except Exception as e:
            print(f"[{name}] {q!r}: FAILED {e}")
            continue
        secs_list = d.get("contents", {}).get("tabbedSearchResultsRenderer", {}).get("tabs", [{}])[0].get("tabRenderer", {}).get("content", {}).get("sectionListRenderer", {}).get("contents", [])
        shelf = (secs_list[-1] if secs_list else {}).get("musicShelfRenderer", {})
        items = shelf.get("contents", [])
        print(f"[{name}] {q!r}: {len(secs_list)} sections, {len(items)} rows in the last shelf")
        for it in items[:10]:
            r = it.get("musicResponsiveListItemRenderer", {})
            cols = r.get("flexColumns", [])
            title = "".join(x.get("text", "") for x in cols[0]["musicResponsiveListItemFlexColumnRenderer"]["text"].get("runs", [])) if cols else ""
            runs = cols[1]["musicResponsiveListItemFlexColumnRenderer"]["text"].get("runs", []) if len(cols) > 1 else []
            g = groups(runs)
            artists = [x["text"] for x in g[0][0::2]] if g and g[0] else []
            album = g[1][0]["text"] if len(g) > 1 and g[1] and g[1][0].get("navigationEndpoint", {}).get("browseEndpoint") else ""
            dur = g[-1][0]["text"] if g and g[-1] else ""
            mvt = (r.get("overlay", {}).get("musicItemThumbnailOverlayRenderer", {}).get("content", {}).get("musicPlayButtonRenderer", {})
                   .get("playNavigationEndpoint", {}).get("watchEndpoint", {}).get("watchEndpointMusicSupportedConfigs", {})
                   .get("watchEndpointMusicConfig", {}).get("musicVideoType", ""))
            print(f"   {title!r} | raw line: {''.join(x.get('text','') for x in runs)!r} | artists={artists} album={album!r} {mvt} {dur}")
            out.write("\t".join([q, title, "|".join(artists), album, mvt, str(secs(dur)), "1" if name == "videos" else "0"]) + "\n")
out.close()

# The app sends core's own filter string (URL-encoded padding "%3D%3D" inside the JSON body) and the
# user's locale (gl from Settings, default VN; hl from the app language). Same query, each variant.
def rows(d):
    sl = d.get("contents", {}).get("tabbedSearchResultsRenderer", {}).get("tabs", [{}])[0].get("tabRenderer", {}).get("content", {}).get("sectionListRenderer", {}).get("contents", [])
    return len(sl), len((sl[-1] if sl else {}).get("musicShelfRenderer", {}).get("contents", [])), [list(x.keys())[0] for x in sl]
for label, params, hl, gl in [
    ("core FILTER_SONG (%3D%3D), en/US", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D", "en", "US"),
    ("core FILTER_SONG (%3D%3D), fa/VN", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D", "fa", "VN"),
    ("core FILTER_SONG (%3D%3D), fa/IR", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D", "fa", "IR"),
    ("songs (==), fa/IR", SONGS, "fa", "IR"),
    ("quackify songs param, en/US", "EgWKAQIIAWoKEAkQChAFEAMQBA==", "en", "US"),
]:
    try:
        n, r, kinds = rows(search("Amiga Mía Alejandro Sanz", params, hl, gl))
        print(f"[variant] {label}: {n} sections {kinds}, {r} rows in the last shelf")
    except Exception as e:
        print(f"[variant] {label}: FAILED {e}")
