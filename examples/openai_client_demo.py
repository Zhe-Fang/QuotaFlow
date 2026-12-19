"""
Zero-dependency Python demo showing how any OpenAI-compatible client
uses QuotaFlow for model discovery (/v1/models), non-streaming chat, SSE streaming (stream=true),
and automatic primary->backup failover.

Usage:
    python examples/openai_client_demo.py
"""
import json
import urllib.request
import uuid

BASE_URL = "http://localhost:8080/v1"
API_KEY = "qf_live_datapilot_demo_key_2026"


def list_models():
    req = urllib.request.Request(f"{BASE_URL}/models", headers={"Authorization": f"Bearer {API_KEY}"})
    with urllib.request.urlopen(req, timeout=10) as resp:
        data = json.loads(resp.read().decode("utf-8"))
        print("Available models:", [m["id"] for m in data.get("data", [])])


def call_chat(prompt: str, model: str = "gpt-6.1-sol", idempotency_key: str | None = None):
    payload = json.dumps({
        "model": model,
        "messages": [
            {"role": "system", "content": "You are a concise AI assistant."},
            {"role": "user", "content": prompt},
        ],
        "max_tokens": 128,
        "temperature": 0.2,
    }).encode("utf-8")

    headers = {"Content-Type": "application/json", "Authorization": f"Bearer {API_KEY}"}
    if idempotency_key:
        headers["Idempotency-Key"] = idempotency_key

    req = urllib.request.Request(f"{BASE_URL}/chat/completions", data=payload, headers=headers, method="POST")
    with urllib.request.urlopen(req, timeout=15) as resp:
        body = json.loads(resp.read().decode("utf-8"))
        print(f"HTTP {resp.status} | channel={resp.headers.get('X-QuotaFlow-Channel')} "
              f"| cost={resp.headers.get('X-QuotaFlow-Cost-MicroUsd')} microUSD "
              f"| balance={resp.headers.get('X-QuotaFlow-Balance-MicroUsd')} microUSD")
        print("Reply:", body["choices"][0]["message"]["content"])


def call_chat_stream(prompt: str, model: str = "gpt-6.1-sol"):
    payload = json.dumps({
        "model": model,
        "messages": [{"role": "user", "content": prompt}],
        "max_tokens": 128,
        "stream": True,
    }).encode("utf-8")
    req = urllib.request.Request(
        f"{BASE_URL}/chat/completions",
        data=payload,
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {API_KEY}"},
        method="POST",
    )
    chunks = []
    with urllib.request.urlopen(req, timeout=15) as resp:
        for raw_line in resp:
            line = raw_line.decode("utf-8").strip()
            if line.startswith("data:"):
                payload_str = line[5:].strip()
                if not payload_str or payload_str == "[DONE]":
                    continue
                frame = json.loads(payload_str)
                choices = frame.get("choices") or []
                if choices:
                    delta = choices[0].get("delta", {}).get("content")
                    if delta:
                        chunks.append(delta)
                if frame.get("usage") is not None:
                    print("SSE Final Usage:", frame["usage"])
    print("SSE Reassembled Reply:", "".join(chunks))


if __name__ == "__main__":
    print("0) Auto-discover models via GET /v1/models:")
    list_models()
    print("\n1) Normal non-streaming chat call:")
    call_chat("Summarize Q4 operational metrics", idempotency_key=f"demo-{uuid.uuid4().hex[:8]}")
    print("\n2) Streaming SSE call (stream=true):")
    call_chat_stream("Stream Q4 variance explanation")
    print("\n3) Primary channel failure -> automatic backup failover:")
    call_chat("[SIMULATE_PRIMARY_FAIL] Re-run plan with backup channel")
