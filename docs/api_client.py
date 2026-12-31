#!/usr/bin/env python3
"""Generate an image on a phone running Local Dream in host mode.

    python3 api_client.py PHONE_IP                      # list installed models
    python3 api_client.py PHONE_IP MODEL_ID "a cat"     # writes output.png
"""
import base64
import json
import sys
import time
import urllib.request


def call(url, body=None, timeout=30):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(url, data, {"Content-Type": "application/json"})
    return urllib.request.urlopen(request, timeout=timeout)


def healthy(generation):
    try:
        with call(f"{generation}/health", timeout=5) as response:
            return response.status == 200
    except OSError:  # nothing listens until the model has loaded
        return False


def select(control, generation, model_id, width, height):
    call(f"{control}/select", {"model_id": model_id, "width": width, "height": height})
    for _ in range(180):
        time.sleep(1)
        status = json.load(call(f"{control}/status"))
        if status["state"] == "error":
            raise RuntimeError(status["message"])
        # Also compare the selection: /status may still describe the old model.
        # "running" only means the process started, so wait for /health too.
        if (status["state"], status["serving_model_id"], status["width"], status["height"]) == (
            "running", model_id, width, height,
        ) and healthy(generation):
            return
    raise TimeoutError("model did not start")


def generate(generation, **params):
    body = {"output_format": "png", **params}
    # /generate streams server-sent events; the image is in the last one.
    with call(f"{generation}/generate", body, timeout=1800) as response:
        for line in response:
            if not line.startswith(b"data: "):
                continue
            event = json.loads(line[6:])
            if event["type"] == "progress":
                print(f"step {event['step']}/{event['total_steps']}")
            elif event["type"] == "error":
                raise RuntimeError(event["message"])
            elif event["type"] == "complete":
                return base64.b64decode(event["image"])
    raise RuntimeError("stream ended without an image")


def main():
    host = sys.argv[1]
    control, generation = f"http://{host}:8808", f"http://{host}:8081"
    models = {m["id"]: m for m in json.load(call(f"{control}/models"))["models"]}
    if len(sys.argv) < 4:
        print("\n".join(f"{m['id']}\t{m['name']}" for m in models.values()))
        return
    model = models[sys.argv[2]]
    size = model["generation_size"]
    select(control, generation, model["id"], size, size)
    defaults = model["defaults"]
    image = generate(
        generation, prompt=sys.argv[3], negative_prompt=defaults["negative_prompt"],
        steps=int(defaults["steps"]), cfg=defaults["cfg"], scheduler=defaults["scheduler"],
        width=size, height=size,
    )
    with open("output.png", "wb") as output:
        output.write(image)
    print("saved output.png")


if __name__ == "__main__":
    main()
