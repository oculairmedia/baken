"""Optional direct STT cross-check against the operator-selected HTTP(S) authority."""
from dataclasses import dataclass
import http.client
import json
from urllib.parse import SplitResult, urlsplit
import uuid


MAX_RESPONSE = 1024 * 1024


@dataclass(frozen=True)
class SttEndpoint:
    scheme: str
    host: str
    port: int | None
    target: str

    @property
    def origin(self) -> str:
        host_label = f"[{self.host}]" if ":" in self.host else self.host
        port_label = "" if self.port is None else f":{self.port}"
        return f"{self.scheme}://{host_label}{port_label}"


def parse_url(url: str) -> SplitResult:
    if not isinstance(url, str):
        raise ValueError
    if any(char.isspace() or ord(char) < 32 for char in url):
        raise ValueError
    return urlsplit(url)


def validated_authority(endpoint: SplitResult) -> tuple[str, int | None]:
    host, port = endpoint.hostname, endpoint.port
    if not host or port == 0:
        raise ValueError
    # An empty username is still userinfo, and password is absent whenever username is absent.
    if endpoint.username is not None or endpoint.fragment:
        raise ValueError
    return host, port


def endpoint_from_url(url: str) -> SttEndpoint:
    endpoint = parse_url(url)
    if endpoint.scheme not in ("http", "https"):
        raise ValueError
    host, port = validated_authority(endpoint)
    target = endpoint.path or "/"
    if endpoint.query:
        target += "?" + endpoint.query
    return SttEndpoint(endpoint.scheme, host, port, target)


def transcription_check(url: str, wav: bytes) -> dict:
    try:
        endpoint = endpoint_from_url(url)
    except ValueError:
        return {"error": "invalid STT HTTP(S) endpoint"}

    result = {"engine": endpoint.origin}
    try:
        result["reply_rendered"] = transcribe(endpoint, wav)
    except (OSError, ValueError, http.client.HTTPException):
        result["error"] = "STT HTTP request failed"
    else:
        result["note"] = "machine check only; needs a human listen"
    return result


def transcribe(endpoint: SttEndpoint, wav: bytes) -> str:
    boundary = uuid.uuid4().hex
    body = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"r.wav\"\r\n"
        "Content-Type: audio/wav\r\n\r\n"
    ).encode() + wav + (
        f"\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"response_format\""
        f"\r\n\r\njson\r\n--{boundary}--\r\n"
    ).encode()
    connection_type = http.client.HTTPSConnection if endpoint.scheme == "https" else http.client.HTTPConnection
    connection = connection_type(endpoint.host, endpoint.port, timeout=60)
    try:
        # Direct connection, with a single POST. No redirects or environment proxy.
        connection.request("POST", endpoint.target, body, {"Content-Type": f"multipart/form-data; boundary={boundary}"})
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
