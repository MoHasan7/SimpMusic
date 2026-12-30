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
CTX = {"client": {"clientName": "WEB_REMIX", "clientVersion": "1.20250101.01.00", "hl": "en", "gl": "US"}}


def call(endpoint, body, host="music.youtube.com", ctx=CTX):
    body = dict(body, context=ctx)
    req = urllib.request.Request(f"https://{host}/youtubei/v1/{endpoint}?prettyPrint=false", json.dumps(body).encode(),
                                 {"Content-Type": "application/json", "Origin": f"https://{host}", "User-Agent": UA})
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


def main():
    q = "Amiga Mía Alejandro Sanz"
    _, songs = call("search", {"query": q, "params": "EgWKAQIIAWoKEAkQBRAKEAMQBA=="})
    _, vids = call("search", {"query": q, "params": "EgWKAQIQAWoKEAkQChAFEAMQBA=="})
    atv, omv = first_id(songs, "MUSIC_VIDEO_TYPE_ATV"), first_id(vids, "MUSIC_VIDEO_TYPE_OMV")
    print(f"search: ATV={atv} OMV={omv}")
    if atv and omv:
        open(f"{OUT}/ids.txt", "w").write(f"{atv} {omv}\n")
    for name, vid in (("atv", atv), ("omv", omv)):
        if not vid:
            continue
        st, d = call("next", {"videoId": vid, "isAudioOnly": True, "enablePersistentPlaylistPanel": True,
                              "tunerSettingValue": "AUTOMIX_SETTING_NORMAL"})
        json.dump(d, open(f"{OUT}/next_{name}.json", "w"))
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
              f"error={d.get('error', {}).get('status')}")
    st, d = call("browse", {"browseId": "VLLL"}, host="www.youtube.com",
                 ctx={"client": {"clientName": "WEB", "clientVersion": "2.20250101.01.00", "hl": "en", "gl": "US"}})
    alerts = [a.get("text", {}).get("simpleText") or "".join(r.get("text", "") for r in a.get("text", {}).get("runs", []))
              for a in walk(d, "alertRenderer")]
    print(f"browse VLLL (YouTube WEB, no cookie): HTTP {st}, keys={sorted(d.keys())[:8]}, alerts={alerts[:2]}")


try:
    main()
except Exception as e:  # the check falls back to saved fixtures
    print(f"likes probe failed: {e}")
