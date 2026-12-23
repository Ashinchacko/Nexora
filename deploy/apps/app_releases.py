"""Discover and validate supported Immich releases from the official repository."""

import json
import re
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener

import yaml

from app_common import Blocked, atomic_write, read_file, require, run, save
import immich

API = "https://api.github.com/repos/immich-app/immich/releases/latest"
RELEASE = "https://github.com/immich-app/immich/releases"
MAX_RESPONSE = 262144
VERSION = re.compile(r"v([0-9]{1,6})\.([0-9]{1,6})\.([0-9]{1,6})")
RUNTIME_IMAGES = ("immich-server", "immich-machine-learning")

def recognized_vectorchord_notice(release):
    notes = release.get("notes", "").lower()
    return (release["version"] == "v4.0.1" and "vchord minimum" in notes
            and "minimum version is now `v0.4`" in notes)


def version(tag):
    match = VERSION.fullmatch(tag) if isinstance(tag, str) else None
    return tuple(map(int, match.groups())) if match else None


class ReleaseUnavailable(Blocked):
    def __init__(self, message, retry_at):
        super().__init__(message)
        self.retry_at = retry_at


def latest(etag=None):
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "Nexora-Apps"}
    if etag:
        headers["If-None-Match"] = etag
    request = Request(API, headers=headers)
    opener = build_opener(ProxyHandler({}), immich.ReleaseRedirects())
    try:
        with opener.open(request, timeout=8) as response:
            require(response.geturl() == API, "GitHub release discovery returned an unexpected URL.")
            response_etag = response.headers.get("ETag", "")
            raw = response.read(MAX_RESPONSE + 1)
    except HTTPError as exc:
        with exc:
            if exc.code == 304 and etag:
                return None
            if exc.code == 429 or (exc.code == 403 and (
                    exc.headers.get("X-RateLimit-Remaining") == "0" or exc.headers.get("Retry-After"))):
                now = int(time.time())
                retry = exc.headers.get("Retry-After", "")
                reset = exc.headers.get("X-RateLimit-Reset", "")
                delay = int(retry) if re.fullmatch(r"[0-9]{1,8}", retry) else 60
                if exc.headers.get("X-RateLimit-Remaining") == "0" and re.fullmatch(r"[0-9]{1,12}", reset):
                    delay = max(delay, int(reset) - now)
                raise ReleaseUnavailable("GitHub is limiting release checks. Try again later.",
                                         now + min(3600, max(30, delay))) from None
            raise Blocked(f"GitHub rejected the official Immich release request (HTTP {exc.code}).") from None
    except (URLError, TimeoutError):
        raise Blocked("The server could not connect securely to api.github.com. Check its Internet connection and clock.") from None
    require(len(raw) <= MAX_RESPONSE, "GitHub returned too much release information.")
    value = json.loads(raw)
    tag = value.get("tag_name")
    require(version(tag) is not None and value.get("draft") is False and value.get("prerelease") is False,
            "GitHub did not report a stable Immich release.")
    assets = {}
    for entry in value.get("assets", []):
        if not isinstance(entry, dict) or entry.get("name") not in immich.ASSETS:
            continue
        name = entry["name"]
        expected = f"{RELEASE}/download/{tag}/{name}"
        digest = entry.get("digest") or ""
        size = entry.get("size")
        if (entry.get("browser_download_url") == expected and isinstance(digest, str)
                and re.fullmatch(r"sha256:[0-9a-f]{64}", digest) and type(size) is int
                and 0 < size <= immich.MAX_ASSET_BYTES):
            assets[name] = {"url": expected, "sha256": digest[7:], "bytes": size}
    notes = value.get("body")
    notes = notes if isinstance(notes, str) else ""
    return {"version": tag, "assets": assets, "notes": notes.strip()[:8000],
            "breaking": bool(re.search(r"(?im)^#{1,6} .*breaking changes", notes)),
            "etag": response_etag if valid_etag(response_etag) else ""}


def valid_etag(value):
    return isinstance(value, str) and re.fullmatch(r'(?:W/)?"[a-zA-Z0-9._:-]{1,180}"', value) is not None


def get(path, *, refresh=False):
    now = int(time.time())
    try:
        cached = json.loads(read_file(path))
    except (FileNotFoundError, ValueError):
        cached = {}
    if not isinstance(cached, dict) or type(cached.get("checkedAt")) is not int:
        cached = {}
    previous = {key: cached[key] for key in ("version", "assets", "notes", "breaking", "etag") if key in cached}
    if not (version(previous.get("version")) and isinstance(previous.get("assets"), dict)
            and isinstance(previous.get("notes"), str)):
        previous = {}
    age = now - cached.get("checkedAt", 0)
    retry_at = cached.get("retryAt")
    if cached.get("error") and type(retry_at) is int and now < retry_at <= now + 3600:
        return cached
    if previous and not cached.get("error") and 0 <= age < (15 if refresh else 1800):
        return cached
    etag = previous.get("etag")
    try:
        updated = latest(etag if valid_etag(etag) else None)
        result = updated if updated is not None else previous
    except ReleaseUnavailable as exc:
        result = previous | {"error": str(exc), "retryAt": exc.retry_at}
    except (OSError, ValueError, TypeError, AttributeError, Blocked) as exc:
        message = str(exc) if isinstance(exc, Blocked) else "GitHub returned unreadable Immich release data."
        result = previous | {"error": message, "retryAt": now + 60}
    result["checkedAt"] = now
    save(path, result)
    return result


def project_status(job, release):
    if release.get("error"):
        return {"state": "unavailable", "message": release["error"], "checkedAt": release["checkedAt"]}
    current, target = version(job.get("version")), version(release.get("version"))
    view = {"checkedAt": release["checkedAt"], "version": release["version"],
            "url": f"{RELEASE}/tag/{release['version']}", "notes": release.get("notes", "")}
    if current is None or target is None:
        return view | {"state": "blocked", "message": "The installed Immich version could not be verified."}
    if target <= current:
        return view | {"state": "current"}
    reason = ""
    if not job.get("registered") or job["config"].get("layout") != 2:
        reason = "Automatic upgrades require a verified one-drive Immich deployment."
    elif job.get("upgradeUnconfirmed"):
        reason = "The previous upgrade did not finish verification. Review its log and restore point before continuing."
    elif target != (current[0], current[1], current[2] + 1):
        reason = "This release skips versions or changes a major or minor version. Review the upstream migration path."
    elif set(release["assets"]) != set(immich.ASSETS):
        reason = "The official Compose or environment asset has no verifiable GitHub checksum."
    elif not release.get("notes"):
        reason = "This release has no release notes to review."
    elif (release.get("breaking") or re.search(r"(?im)^#{1,6} .*breaking changes", release["notes"])) and not recognized_vectorchord_notice(release):
        reason = "The release notes declare breaking changes. Review the upstream steps before upgrading."
    return view | ({"state": "blocked", "message": reason} if reason else {"state": "available"})


def verify_database(release, database, podman):
    if release["version"] != "v4.0.1":
        return
    try:
        extension = run(podman, "exec", "--user", "postgres", database, "psql", "--no-password",
                        "--no-psqlrc", "--tuples-only", "--no-align", "--dbname=immich", "--command",
                        "SELECT extversion FROM pg_extension WHERE extname = 'vchord'")
    except Blocked:
        extension = ""
    observed = version("v" + extension)
    require(observed is not None and observed >= (0, 4, 0),
            "Immich v4.0.1 needs VectorChord 0.4 or newer. Nexora could not verify it in your database. Follow the release’s database migration guide.")


def pinned_image(service, target, podman):
    repository = f"ghcr.io/immich-app/{service}"
    tag = f"{repository}:{target}"
    run(podman, "pull", tag, timeout=1800)
    values = json.loads(run(podman, "image", "inspect", "--format", "{{json .RepoDigests}}", tag))
    require(isinstance(values, list), "Podman did not return a verified official image digest.")
    matches = {entry for entry in values if isinstance(entry, str)
               and re.fullmatch(re.escape(repository) + r"@sha256:[0-9a-f]{64}", entry)}
    require(len(matches) == 1, "Podman did not return one official Immich image digest.")
    return f"{tag}@{matches.pop().split('@', 1)[1]}"


def prepare(job, release, paths, podman):
    """Build a candidate and reject structural, dependency and environment changes."""
    config = job["config"]
    old_project = paths["config"]
    old_compose = read_file(old_project / "compose.yaml")
    old_env = read_file(old_project / ".env")
    previous = yaml.safe_load(old_compose)
    require(isinstance(previous, dict) and isinstance(previous.get("services"), dict),
            "The saved Compose project could not be reviewed.")
    originals = previous["services"]
    images = {name: data["image"] for name, data in originals.items()}
    upstream = immich.download_asset(release["assets"]["docker-compose.yml"])
    env = immich.download_asset(release["assets"]["example.env"])
    previous_env = immich.render_env(env, paths["media"], paths["database"], config["ml"], config["timezone"],
                                      model_cache=paths["model_cache"])
    previous_env = previous_env.replace(f"IMMICH_VERSION={immich.VERSION}\n".encode(),
                                        f"IMMICH_VERSION={job['version']}\n".encode(), 1)
    require(previous_env == old_env, "The release changes Immich environment requirements. Review its migration instructions.")
    owned_network = bool(previous.get("networks"))
    comparable = immich.render_compose(upstream, images, config["port"], config["ml"], job["jobId"],
                                       model_cache=paths["model_cache"], owned_network=owned_network)
    # Force review of any upstream shape change, including database/cache images.
    require(yaml.safe_load(comparable) == previous,
            "The release changes Compose services, networking or storage. Review its migration instructions.")
    for service in RUNTIME_IMAGES:
        if service in images:
            images[service] = pinned_image(service, release["version"], podman)
    new_compose = immich.render_compose(upstream, images, config["port"], config["ml"], job["jobId"],
                                        model_cache=paths["model_cache"], owned_network=owned_network)
    new_env = previous_env.replace(f"IMMICH_VERSION={job['version']}\n".encode(),
                                   f"IMMICH_VERSION={release['version']}\n".encode(), 1)
    return {"compose.yaml": new_compose, ".env": new_env}


def preserve(project, folder, version_tag):
    for name in ("compose.yaml", ".env"):
        path = folder / f"before-{version_tag}-{name.removeprefix('.')}"
        content = read_file(project / name)
        if path.exists():
            require(read_file(path) == content, "A previous upgrade has a different saved configuration.")
        else:
            atomic_write(path, content.decode("utf-8"))
