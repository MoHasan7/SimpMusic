#!/usr/bin/env python3
"""SimpMusic Fix CI probe for likes sync (no sign-in, public response shape only).

Writes fixtures for fix/ci/LikesParserCheck.kt into the directory given as argv[1]:
  next_atv.json / next_omv.json  YouTube Music `next` (WEB_REMIX) for the song (ATV) and the music
                                 video (OMV) of one track, exactly what the app's like check parses.
  ids.txt                        "<atv id> <omv id>" found by search.
and prints what matters for the two open questions:
  1. does the queue row carry `playlistPanelVideoWrapperRenderer.counterpart` and does a row menu
     carry the like toggle (signed out it usually does not: the like state needs a cookie);
  2. how YouTube Music answers a browse of VLLL / VLLM without a cookie (status + top-level keys).
Never fails the build: a blocked runner just writes nothing and the check uses the saved fixtures.
"""
import json, os, sys, urllib.request, urllib.error

OUT = sys.argv[1] if len(sys.argv) > 1 else "likes-live"
os.makedirs(OUT, exist_ok=True)
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
CTX = {"client": {"clientName": "WEB_REMIX", "clientVersion": "1.20251215.01.00", "hl": "en", "gl": "US"}}
VISITOR = {}


def call(endpoint, body, host="music.youtube.com", ctx=CTX):
    ctx = json.loads(json.dumps(ctx))
    headers = {"Content-Type": "application/json", "Origin": f"https://{host}", "Referer": f"https://{host}/", "User-Agent": UA}
    if VISITOR.get(host):
        ctx["client"]["visitorData"] = VISITOR[host]
        headers["X-Goog-Visitor-Id"] = VISITOR[host]
    if host == "music.youtube.com":
        headers["X-YouTube-Client-Name"] = "67"
        headers["X-YouTube-Client-Version"] = ctx["client"]["clientVersion"]
    body = dict(body, context=ctx)
    req = urllib.request.Request(f"https://{host}/youtubei/v1/{endpoint}?prettyPrint=false", json.dumps(body).encode(), headers)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.load(e)
        except Exception:
            return e.code, {}


def walk(o, key):
    if isinstance(o, dict):
        for k, v in o.items():
            if k == key:
                yield v
            yield from walk(v, key)
    elif isinstance(o, list):
        for v in o:
            yield from walk(v, key)


def first_id(d, vtype):
    for r in walk(d, "musicResponsiveListItemRenderer"):
        s = json.dumps(r)
        if vtype in s:
            for w in walk(r, "watchEndpoint"):
                if "videoId" in w:
                    return w["videoId"]
    return None


def texts(o):
    return [r.get("text", "") for r in walk(o, "runs") for r in (r if isinstance(r, list) else [])][:12]


def main():
    st, home = call("browse", {"browseId": "FEmusic_home"})
    VISITOR["music.youtube.com"] = home.get("responseContext", {}).get("visitorData")
    print(f"home: HTTP {st}, visitorData {'present' if VISITOR['music.youtube.com'] else 'missing'}")
    q = "Amiga Mía Alejandro Sanz"
    _, songs = call("search", {"query": q, "params": "EgWKAQIIAWoKEAkQBRAKEAMQBA=="})
    _, vids = call("search", {"query": q, "params": "EgWKAQIQAWoKEAkQChAFEAMQBA=="})
    atv, omv = first_id(songs, "MUSIC_VIDEO_TYPE_ATV"), first_id(vids, "MUSIC_VIDEO_TYPE_OMV")
    print(f"search: ATV={atv} OMV={omv}")
    if atv and omv:
        open(f"{OUT}/ids.txt", "w").write(f"{atv} {omv}\n")
    variants = []
    for name, vid in (("atv", atv), ("omv", omv)):
        if vid:
            # what the app sends (videoId only), and what YouTube Music's web player sends for a radio
            variants.append((name, vid, {"videoId": vid}))
            variants.append((name + "_radio", vid, {"videoId": vid, "playlistId": "RDAMVM" + vid, "isAudioOnly": True,
                                                    "enablePersistentPlaylistPanel": True, "tunerSettingValue": "AUTOMIX_SETTING_NORMAL",
                                                    "watchEndpointMusicSupportedConfigs": {"watchEndpointMusicConfig": {
                                                        "hasPersistentPlaylistPanel": True,
                                                        "musicVideoType": "MUSIC_VIDEO_TYPE_ATV" if name == "atv" else "MUSIC_VIDEO_TYPE_OMV"}}}))
    for name, vid, body in variants:
        st, d = call("next", body)
        rows = [list(r.keys())[0] for r in next(walk(d, "playlistPanelRenderer"), {}).get("contents", []) if isinstance(r, dict) and r]
        print(f"  {name}: queue row kinds={sorted(set(rows))} count={len(rows)}")
        json.dump(d, open(f"{OUT}/next_{name}.json", "w"))
        if st != 200:
            print(f"  next {name} error: {json.dumps(d.get('error', d))[:300]}")
        wrappers = list(walk(d, "playlistPanelVideoWrapperRenderer"))
        counter = [c for w in wrappers for c in w.get("counterpart", [])]
        toggles = [t for t in walk(d, "toggleMenuServiceItemRenderer") if "likeEndpoint" in json.dumps(t.get("defaultServiceEndpoint", {}))]
        likebtn = list(walk(d, "likeButtonRenderer"))
        print(f"next {name} {vid}: HTTP {st}, wrapper rows={len(wrappers)}, counterparts={len(counter)}, "
              f"like toggles in row menus={len(toggles)}, likeButtonRenderer={[(b.get('likeStatus'), b.get('likesAllowed')) for b in likebtn][:2]}")
        if counter:
            c0 = counter[0].get("counterpartRenderer", {}).get("playlistPanelVideoRenderer", {})
            print(f"  first counterpart: {c0.get('videoId')} keys={sorted(c0.keys())[:14]}")
    for bid in ("VLLL", "VLLM"):
        st, d = call("browse", {"browseId": bid})
        print(f"browse {bid} (YouTube Music, no cookie): HTTP {st}, keys={sorted(d.keys())[:8]}, "
              f"error={d.get('error', {}).get('status')}, texts={texts(d.get('contents', {}))}")
        json.dump(d, open(f"{OUT}/browse_{bid}.json", "w"))
    st, d = call("browse", {"browseId": "VLLL"}, host="www.youtube.com",
                 ctx={"client": {"clientName": "WEB", "clientVersion": "2.20250101.01.00", "hl": "en", "gl": "US"}})
    alerts = [a.get("text", {}).get("simpleText") or "".join(r.get("text", "") for r in a.get("text", {}).get("runs", []))
              for a in walk(d, "alertRenderer")]
    print(f"browse VLLL (YouTube WEB, no cookie): HTTP {st}, keys={sorted(d.keys())[:8]}, alerts={alerts[:2]}")


try:
    main()
except Exception as e:  # the check falls back to saved fixtures
    print(f"likes probe failed: {e}")
