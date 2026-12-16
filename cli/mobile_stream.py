"""Short, opt-in background watches. No screenshot is sent to a model."""
import base64
import json
from urllib.request import Request, build_opener, ProxyHandler, HTTPRedirectHandler


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def frames(base, token, device, action):
    body = json.dumps({"target_id": device, "action": action}).encode()
    req = Request(base.rstrip("/") + "/api/mobile/watch", data=body, headers={
        "Authorization": "Bearer " + token, "Content-Type": "application/json",
    })
    opener = build_opener(ProxyHandler({}), NoRedirect())
    display, seq = None, 0
    with opener.open(req, timeout=action["timeout"] + 6) as response:
        while True:
            line = response.readline(850001)
            if not line or len(line) > 850000:
                raise ValueError("interrupted stream")
            event = json.loads(line)
            if not isinstance(event, dict) or "error" in event:
                raise ValueError("watch stopped")
            if event.get("done") is True:
                return
            if not all(type(event.get(k)) is int for k in ("seq", "displayId", "nodeCount")):
                raise ValueError("invalid stream")
            if display is None:
                display = event["displayId"]
            if display != event["displayId"] or event["seq"] <= seq:
                raise ValueError("stale event")
            seq = event["seq"]
            if action["mode"] == "video":
                jpeg = base64.b64decode(event.get("jpeg", ""), validate=True)
                if not jpeg.startswith(b"\xff\xd8") or not jpeg.endswith(b"\xff\xd9"):
                    raise ValueError("invalid frame")
                yield jpeg
            else:
                yield {"seq": seq, "displayId": display, "nodeCount": event["nodeCount"]}
