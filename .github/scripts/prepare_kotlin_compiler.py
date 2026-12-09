#!/usr/bin/env python3
"""Prepare the official Kotlin compiler and POM in a dedicated local Maven repository."""

from __future__ import annotations

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import tomllib
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

from prepare_gradle_distribution import PrepareError, TransportError, _open, _retry


API = "https://api.github.com/repos/JetBrains/kotlin"
MAVEN_PATH = "/maven2/org/jetbrains/kotlin/kotlin-compiler-embeddable"
MAVEN = "https://repo.maven.apache.org" + MAVEN_PATH
MAVEN_MIRROR = "https://maven-central.storage-download.googleapis.com" + MAVEN_PATH


@dataclass(frozen=True)
class Compiler:
    version: str
    filename: str
    gradle_user_home: Path


def load_compiler(versions_file: Path, gradle_user_home: Path) -> Compiler:
    with versions_file.open("rb") as source:
        versions = tomllib.load(source).get("versions", {})
    version = versions.get("kotlin") if isinstance(versions, dict) else None
    if not isinstance(version, str) or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise PrepareError("A stable Kotlin version is required in the version catalog")
    return Compiler(version, f"kotlin-compiler-embeddable-{version}.jar", gradle_user_home)


def get_release_asset(config: Compiler, token: str) -> dict:
    def read_release():
        with _open(f"{API}/releases/tags/v{config.version}", token, "application/vnd.github+json") as response:
            return response.read(2 * 1024 * 1024)
    try:
        release = json.loads(_retry(read_release))
        assets = [asset for asset in release["assets"] if asset.get("name") == config.filename]
        if len(assets) != 1:
            raise PrepareError("Exactly one official Kotlin compiler asset is required")
        asset = assets[0]
        if (type(asset.get("id")) is not int or asset["id"] <= 0
                or type(asset.get("size")) is not int or asset["size"] <= 0
                or not isinstance(asset.get("digest"), str)
                or not re.fullmatch(r"sha256:[0-9a-f]{64}", asset["digest"])
                or asset.get("url") != f"{API}/releases/assets/{asset['id']}"):
            raise PrepareError("Invalid official Kotlin compiler asset metadata")
        return asset
    except (KeyError, TypeError, AttributeError, json.JSONDecodeError):
        raise PrepareError("Invalid official Kotlin release metadata") from None


class MavenRedirectHandler(urllib.request.HTTPRedirectHandler):
    def __init__(self, hostname: str = "repo.maven.apache.org"):
        self.hostname = hostname

    def redirect_request(self, request, response, code, message, headers, new_url):
        parsed = urllib.parse.urlsplit(new_url)
        if (parsed.scheme != "https" or parsed.hostname != self.hostname
                or parsed.username or parsed.password or parsed.port not in (None, 443)):
            raise PrepareError("Refusing a nonofficial Maven checksum destination")
        return super().redirect_request(request, response, code, message, headers, new_url)


def _open_maven(config: Compiler, filename: str, repository: str = MAVEN):
    if repository not in (MAVEN, MAVEN_MIRROR):
        raise PrepareError("Refusing a nonofficial Maven repository")
    # This separate client never receives the step's GitHub token.
    request = urllib.request.Request(f"{repository}/{config.version}/{filename}",
                                     headers={"User-Agent": "kotlin-compiler-prefetch"})
    handler = MavenRedirectHandler(urllib.parse.urlsplit(repository).hostname)
    return urllib.request.build_opener(handler).open(request, timeout=60)


def _maven_bytes(config: Compiler, filename: str, limit: int) -> bytes:
    def read_file(repository):
        with _open_maven(config, filename, repository) as response:
            result = response.read(limit + 1)
            if len(result) > limit:
                raise PrepareError("Official Maven file exceeds the expected limit")
            return result
    try:
        return _retry(lambda: read_file(MAVEN))
    except TransportError:
        # Retry metadata transport, never malformed metadata or failed integrity checks.
        print("Kotlin compiler: Maven Central metadata unavailable; trying the pinned Central mirror.")
        return _retry(lambda: read_file(MAVEN_MIRROR))


def get_maven_sha1(config: Compiler, filename: str | None = None) -> str:
    sha1 = _maven_bytes(config, (filename or config.filename) + ".sha1", 256).decode("ascii").strip()
    if not re.fullmatch(r"[0-9a-fA-F]{40}", sha1):
        raise PrepareError("Invalid Maven Central compiler SHA1")
    return sha1.lower()


def get_maven_pom(config: Compiler) -> tuple[bytes, str]:
    filename = config.filename.removesuffix(".jar") + ".pom"
    pom = _maven_bytes(config, filename, 1024 * 1024)
    sha1 = get_maven_sha1(config, filename)
    if hashlib.sha1(pom).hexdigest() != sha1:
        raise PrepareError("Official Kotlin POM does not match its Maven SHA1")
    try:
        root = ET.fromstring(pom)
    except ET.ParseError:
        raise PrepareError("Official Kotlin POM is not valid XML") from None
    namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
    if (root.tag != "{http://maven.apache.org/POM/4.0.0}project"
            or root.findtext("m:groupId", namespaces=namespace) != "org.jetbrains.kotlin"
            or root.findtext("m:artifactId", namespaces=namespace) != "kotlin-compiler-embeddable"
            or root.findtext("m:version", namespaces=namespace) != config.version
            or root.find("m:distributionManagement/m:relocation", namespace) is not None):
        raise PrepareError("Official Kotlin POM coordinates do not match the version catalog")
    return pom, sha1


def repository_path(config: Compiler) -> Path:
    root = config.gradle_user_home.resolve()
    destination = (root / "codex-official-kotlin-maven").resolve()
    if not destination.is_relative_to(root):
        raise PrepareError("Compiler repository path escapes GRADLE_USER_HOME")
    return destination


def artifact_path(config: Compiler) -> Path:
    root = repository_path(config)
    destination = (root / "org/jetbrains/kotlin/kotlin-compiler-embeddable"
                   / config.version / config.filename).resolve()
    if not destination.is_relative_to(root):
        raise PrepareError("Compiler artifact path escapes its dedicated repository")
    return destination


def _hashes(path: Path) -> tuple[str, str]:
    sha1, sha256 = hashlib.sha1(), hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(1024 * 1024):
            sha1.update(chunk)
            sha256.update(chunk)
    return sha1.hexdigest(), sha256.hexdigest()


class CompilerStageError(PrepareError):
    """A fixed failure label safe for CI logs."""


@contextmanager
def _stage(label: str):
    try:
        yield
    except CompilerStageError:
        raise
    except (PrepareError, OSError, ValueError) as error:
        raise CompilerStageError(f"{label} ({type(error).__name__})") from None


def _download_verified(open_response, asset: dict, destination: Path, sha1: str,
                       *, github: bool = False) -> None:
    expected_sha256 = asset["digest"].removeprefix("sha256:")

    def transfer():
        total = 0
        actual_sha1, actual_sha256 = hashlib.sha1(), hashlib.sha256()
        with open_response() as response:
            content_type = getattr(response, "headers", {}).get("Content-Type", "")
            if github and content_type.split(";", 1)[0].strip().lower() in {
                "application/json", "application/vnd.github+json"
            }:
                # The official asset API can return metadata rather than binary bytes.
                raise TransportError("Official GitHub asset response was JSON instead of a JAR")
            try:
                output = destination.open("wb")
            except OSError:
                raise PrepareError("Cannot open temporary Kotlin compiler destination") from None
            with output:
                while chunk := response.read(1024 * 1024):
                    total += len(chunk)
                    if total > asset["size"]:
                        raise PrepareError("Kotlin compiler download exceeds the official asset size")
                    actual_sha1.update(chunk)
                    actual_sha256.update(chunk)
                    try:
                        output.write(chunk)
                    except OSError:
                        raise PrepareError("Cannot write temporary Kotlin compiler destination") from None
        if (total != asset["size"] or actual_sha1.hexdigest() != sha1
                or actual_sha256.hexdigest() != expected_sha256):
            raise PrepareError("Kotlin compiler size, Maven SHA1 and official SHA256 must all match")

    _retry(transfer)


def download_compiler(config: Compiler, asset: dict, destination: Path, sha1: str, token: str) -> None:
    with _stage("GitHub release JAR download or integrity check"):
        try:
            _download_verified(lambda: _open(asset["url"], token, "application/octet-stream"),
                               asset, destination, sha1, github=True)
            return
        except TransportError:
            print("Kotlin compiler: GitHub release JAR unavailable; trying the official Maven Central JAR.")
    with _stage("Maven Central fallback JAR download or integrity check"):
        _download_verified(lambda: _open_maven(config, config.filename), asset, destination, sha1)


def prepare_compiler(config: Compiler, token: str = "", cached_only: bool = False) -> str:
    with _stage("GitHub release metadata"):
        asset = get_release_asset(config, token)
    with _stage("Maven Central JAR SHA1"):
        sha1 = get_maven_sha1(config)
    with _stage("Maven Central POM and its SHA1"):
        pom, pom_sha1 = get_maven_pom(config)
    destination = artifact_path(config)
    pom_path = destination.with_suffix(".pom")
    expected_sha256 = asset["digest"].removeprefix("sha256:")
    valid_jar = (destination.is_file() and destination.stat().st_size == asset["size"]
                 and _hashes(destination) == (sha1, expected_sha256))
    companions = {pom_path: pom, destination.with_suffix(".jar.sha1"): (sha1 + "\n").encode("ascii"),
                  pom_path.with_suffix(".pom.sha1"): (pom_sha1 + "\n").encode("ascii")}
    if valid_jar and all(path.is_file() and path.read_bytes() == data for path, data in companions.items()):
        return "cached-repository"
    if cached_only:
        raise PrepareError("No complete verified compiler Maven repository is available")
    destination.parent.mkdir(parents=True, exist_ok=True)
    if not valid_jar:
        descriptor, temporary = tempfile.mkstemp(prefix=config.filename + ".", suffix=".part", dir=destination.parent)
        os.close(descriptor)
        temporary = Path(temporary)
        try:
            download_compiler(config, asset, temporary, sha1, token)
            os.replace(temporary, destination)
        finally:
            temporary.unlink(missing_ok=True)
    for path, data in companions.items():
        descriptor, temporary = tempfile.mkstemp(prefix=path.name + ".", suffix=".part", dir=path.parent)
        os.close(descriptor)
        temporary = Path(temporary)
        try:
            temporary.write_bytes(data)
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)
    return "prepared-repository"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--versions-file", type=Path, default=Path("gradle/libs.versions.toml"))
    parser.add_argument("--gradle-user-home", type=Path,
                        default=Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")))
    parser.add_argument("--cached-only", action="store_true", help="Require a complete verified local repository; never download the asset")
    args = parser.parse_args(argv)
    try:
        with _stage("Kotlin version catalog"):
            config = load_compiler(args.versions_file, args.gradle_user_home)
        with _stage("local Maven repository preparation"):
            result = prepare_compiler(config, os.environ.get("GH_TOKEN", ""), args.cached_only)
    except CompilerStageError as error:
        print(f"Kotlin compiler preparation failed at {error}.", file=sys.stderr)
        return 1
    except (PrepareError, OSError, ValueError):
        print("Kotlin compiler preparation failed; official POM, version, Maven SHA1 and official JAR SHA256 must agree.", file=sys.stderr)
        return 1
    print(f"Kotlin compiler {config.filename}: {result}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
