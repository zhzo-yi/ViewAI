"""Fetch Filetrans sentence evidence for the benchmark's lossless FLAC derivative."""
import argparse
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path


def https_aliyun(url):
    parts = urllib.parse.urlsplit(url)
    if not parts.hostname or not parts.hostname.endswith(".aliyuncs.com") or parts.username or parts.password:
        raise RuntimeError("Unexpected Filetrans endpoint")
    return parts._replace(scheme="https").geturl()


def transcribe(audio, output):
    key = os.environ["ALIYUN_API_KEY"]
    base = https_aliyun(os.environ.get("ALIYUN_FILETRANS_BASE_URL", "https://dashscope.aliyuncs.com/api/v1"))
    model = "qwen3-asr-flash-filetrans"

    def api(path, payload=None):
        headers = {"Authorization": "Bearer " + key}
        if payload is not None:
            headers.update({"Content-Type": "application/json", "X-DashScope-Async": "enable",
                            "X-DashScope-OssResourceResolve": "enable"})
        request = urllib.request.Request(base.rstrip("/") + path, headers=headers,
                                         data=json.dumps(payload).encode() if payload is not None else None)
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)

    policy = api("/uploads?" + urllib.parse.urlencode({"action": "getPolicy", "model": model}))["data"]
    filename = "viewai-benchmark-" + uuid.uuid4().hex + ".flac"
    object_key = policy["upload_dir"] + "/" + filename
    parameters = {
        "OSSAccessKeyId": policy["oss_access_key_id"], "Signature": policy["signature"],
        "policy": policy["policy"], "key": object_key, "x-oss-object-acl": policy["x_oss_object_acl"],
        "x-oss-forbid-overwrite": policy["x_oss_forbid_overwrite"], "success_action_status": "200"
    }
    boundary = uuid.uuid4().hex
    body = bytearray()
    for field, content in parameters.items():
        body.extend(f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"\r\n\r\n{content}\r\n'.encode())
    body.extend(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
                'Content-Type: audio/flac\r\n\r\n'.encode())
    body.extend(audio.read_bytes())
    body.extend(f'\r\n--{boundary}--\r\n'.encode())
    request = urllib.request.Request(https_aliyun(policy["upload_host"]), data=bytes(body),
                                     headers={"Content-Type": "multipart/form-data; boundary=" + boundary})
    with urllib.request.urlopen(request, timeout=150) as response:
        print("Temporary upload", response.status, flush=True)

    task = api("/services/audio/asr/transcription", {"model": model, "input": {"file_url": "oss://" + object_key},
                                                    "parameters": {"channel_id": [0], "enable_words": False}})["output"]
    task_id = urllib.parse.quote(task["task_id"], safe="")
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        result = api("/tasks/" + task_id)["output"]
        state = result["task_status"]
        if state in ("PENDING", "RUNNING"):
            time.sleep(5)
            continue
        if state != "SUCCEEDED":
            raise RuntimeError(f"Filetrans {state}: {result.get('code', 'no code')}")
        with urllib.request.urlopen(https_aliyun(result["result"]["transcription_url"]), timeout=30) as response:
            payload = json.load(response)
        sentences = [sentence for channel in payload["transcripts"] for sentence in channel["sentences"]]
        sentences.sort(key=lambda sentence: sentence["begin_time"])
        rows = [{"startMs": s["begin_time"], "endMs": s["end_time"], "transcript": s["text"],
                 "ocrTexts": [], "evidenceFrames": [], "evidenceId": f"asr-{i}"} for i, s in enumerate(sentences)]
        if not rows or rows[-1]["endMs"] <= 15 * 60 * 1000 or any(
                not (0 <= row["startMs"] < row["endMs"] <= 1421527) or not row["transcript"].strip() for row in rows):
            raise RuntimeError("Unexpected speech timing or content")
        output.write_text(json.dumps(rows, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"Frozen Europe: {len(rows)} ASR segments, last end {rows[-1]['endMs']} ms", flush=True)
        return
    raise RuntimeError("Filetrans query timed out")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("audio", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        transcribe(args.audio, args.output)
    except urllib.error.HTTPError as error:
        # Signed result URLs and provider messages are kept out of benchmark logs.
        raise SystemExit(f"Filetrans HTTP {error.code}") from None
