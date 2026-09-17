#!/usr/bin/env python3
import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import urllib.parse
import urllib.request


class SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        if urllib.parse.urlsplit(new_url).scheme != "https":
            raise RuntimeError("Image redirect must use HTTPS")
        redirected = super().redirect_request(request, response, code, message, headers, new_url)
        if redirected is not None and urllib.parse.urlsplit(request.full_url).netloc != urllib.parse.urlsplit(new_url).netloc:
            redirected.remove_header("Authorization")
        return redirected


def main():
    parser = argparse.ArgumentParser(description="Download a public Docker Hub image through the host network, verify digests, and load it into the selected Docker daemon.")
    parser.add_argument("image")
    parser.add_argument("--architecture", choices=["arm64", "amd64"], default="arm64")
    parser.add_argument("--proxy")
    args = parser.parse_args()
    if not re.fullmatch(r"(?:[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*:[A-Za-z0-9._-]+", args.image):
        parser.error("Use a public Docker Hub repository:tag, with no registry or digest.")
    name, tag = args.image.rsplit(":", 1)
    repository = name if "/" in name else "library/" + name
    handlers = [urllib.request.ProxyHandler({"http": args.proxy, "https": args.proxy})] if args.proxy else []
    handlers.append(SafeRedirectHandler())
    opener = urllib.request.build_opener(*handlers)
    auth_url = "https://auth.docker.io/token?" + urllib.parse.urlencode({"service": "registry.docker.io", "scope": f"repository:{repository}:pull"})
    with opener.open(auth_url, timeout=60) as response:
        token = json.load(response)["token"]
    base = f"https://registry-1.docker.io/v2/{repository}"
    media = ", ".join(["application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json", "application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json"])

    def request(url):
        return urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": media})

    def digest_matches(data, digest):
        algorithm, expected = digest.split(":", 1)
        if algorithm != "sha256" or hashlib.sha256(data).hexdigest() != expected:
            raise RuntimeError("Image SHA256 mismatch")

    def manifest(reference):
        with opener.open(request(f"{base}/manifests/{reference}"), timeout=60) as response:
            data = response.read()
            digest = response.headers.get("Docker-Content-Digest")
        if digest:
            digest_matches(data, digest)
        if reference.startswith("sha256:"):
            digest_matches(data, reference)
        return json.loads(data), digest

    document, resolved = manifest(tag)
    if "manifests" in document:
        matches = [item for item in document["manifests"] if item.get("platform", {}).get("os") == "linux" and item.get("platform", {}).get("architecture") == args.architecture]
        if len(matches) != 1:
            raise RuntimeError("Expected one Linux image for the requested architecture")
        document, resolved = manifest(matches[0]["digest"])
    if "layers" not in document or "config" not in document:
        raise RuntimeError("Not a supported image manifest")
    print(f"Resolved {args.image} linux/{args.architecture} {resolved}", flush=True)

    def blob(digest, destination):
        if not re.fullmatch(r"sha256:[a-f0-9]{64}", digest):
            raise RuntimeError("Unsupported blob digest")
        hasher = hashlib.sha256()
        with opener.open(request(f"{base}/blobs/{digest}"), timeout=180) as response, destination.open("wb") as output:
            while chunk := response.read(1024 * 1024):
                hasher.update(chunk)
                output.write(chunk)
        if "sha256:" + hasher.hexdigest() != digest:
            raise RuntimeError("Downloaded blob SHA256 mismatch")

    with tempfile.TemporaryDirectory(prefix="apphub-image-") as directory:
        work = Path(directory)
        config_name = document["config"]["digest"].split(":", 1)[1] + ".json"
        config_path = work / config_name
        blob(document["config"]["digest"], config_path)
        config = json.loads(config_path.read_text())
        if config.get("architecture") != args.architecture or config.get("os") != "linux":
            raise RuntimeError("Image configuration platform mismatch")
        diff_ids = config.get("rootfs", {}).get("diff_ids", [])
        if len(diff_ids) != len(document["layers"]):
            raise RuntimeError("Layer count mismatch")
        archive_path = work / "image.tar"
        layer_names = []
        with tarfile.open(archive_path, "w") as archive:
            archive.add(config_path, arcname=config_name)
            for index, layer in enumerate(document["layers"]):
                compressed = work / f"layer-{index}.blob"
                plain = work / f"layer-{index}.tar"
                blob(layer["digest"], compressed)
                media_type = layer.get("mediaType", "")
                if media_type.endswith("+gzip") or media_type.endswith(".gzip"):
                    with gzip.open(compressed, "rb") as source, plain.open("wb") as output:
                        shutil.copyfileobj(source, output, 1024 * 1024)
                elif media_type.endswith(".tar"):
                    compressed.rename(plain)
                else:
                    raise RuntimeError("Unsupported layer compression: " + media_type)
                with plain.open("rb") as source:
                    if "sha256:" + hashlib.file_digest(source, "sha256").hexdigest() != diff_ids[index]:
                        raise RuntimeError("Uncompressed layer SHA256 mismatch")
                layer_name = f"{index}/layer.tar"
                archive.add(plain, arcname=layer_name)
                layer_names.append(layer_name)
                plain.unlink()
                compressed.unlink(missing_ok=True)
                print(f"Verified layer {index + 1}/{len(document['layers'])}", flush=True)
            data = json.dumps([{"Config": config_name, "RepoTags": [args.image], "Layers": layer_names}]).encode()
            info = tarfile.TarInfo("manifest.json")
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
        subprocess.run(["docker", "load", "--input", os.fspath(archive_path)], check=True)
    print("Verified image loaded; temporary downloads removed.")


if __name__ == "__main__":
    main()
