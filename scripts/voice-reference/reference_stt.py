"""Optional direct STT cross-check against the operator-selected HTTP(S) authority."""
import http.client
import json
from urllib.parse import urlsplit
import uuid


MAX_RESPONSE = 1024 * 1024


def transcription_check(url: str, wav: bytes) -> dict:
    try:
        if not isinstance(url, str) or any(char.isspace() or ord(char) < 32 for char in url):
            raise ValueError
        endpoint = urlsplit(url)
        if endpoint.scheme not in ("http", "https") or not endpoint.hostname:
            raise ValueError
        if endpoint.username is not None or endpoint.password is not None or endpoint.fragment:
            raise ValueError
        port = endpoint.port
        if port == 0:
            raise ValueError
    except ValueError:
        return {"error": "invalid STT HTTP(S) endpoint"}

    host = endpoint.hostname
    host_label = f"[{host}]" if ":" in host else host
    authority = host_label if port is None else f"{host_label}:{port}"
    result = {"engine": f"{endpoint.scheme}://{authority}"}
    target = endpoint.path or "/"
    if endpoint.query:
        target += "?" + endpoint.query

    try:
        result["reply_rendered"] = transcribe(endpoint.scheme, host, port, target, wav)
    except (OSError, ValueError, http.client.HTTPException):
        result["error"] = "STT HTTP request failed"
    else:
        result["note"] = "machine check only; needs a human listen"
    return result


def transcribe(scheme: str, host: str, port: int | None, target: str, wav: bytes) -> str:
    boundary = uuid.uuid4().hex
    body = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"r.wav\"\r\n"
        "Content-Type: audio/wav\r\n\r\n"
    ).encode() + wav + (
        f"\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"response_format\""
        f"\r\n\r\njson\r\n--{boundary}--\r\n"
    ).encode()
    connection_type = http.client.HTTPSConnection if scheme == "https" else http.client.HTTPConnection
    connection = connection_type(host, port, timeout=60)
    try:
        # Direct connection, with a single POST. No redirects or environment proxy.
        connection.request("POST", target, body, {"Content-Type": f"multipart/form-data; boundary={boundary}"})
        response = connection.getresponse()
        if not 200 <= response.status < 300:
            raise ValueError("STT HTTP response rejected")
        data = response.read(MAX_RESPONSE + 1)
        if len(data) > MAX_RESPONSE:
            raise ValueError("STT HTTP response exceeded the limit")
        payload = json.loads(data)
        if not isinstance(payload, dict) or not isinstance(payload.get("text", ""), str):
            raise ValueError("invalid STT response")
        return payload.get("text", "")
    finally:
        connection.close()
