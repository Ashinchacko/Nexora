"""Prepare the reviewed official Immich release for Nexora's rootless stack."""

import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import stat
import tempfile
from urllib.error import URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, build_opener
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError


VERSION = "v4.0.0"
PROJECT_NAME = "nexora-immich"
CONTAINERS = {
    "immich-server": "immich_server",
    "redis": "immich_redis",
    "database": "immich_postgres",
    "immich-machine-learning": "immich_machine_learning",
}
RELEASE_URL = f"https://github.com/immich-app/immich/releases/download/{VERSION}"
RELEASE_HOSTS = {"github.com", "release-assets.githubusercontent.com"}
ASSETS = ("docker-compose.yml", "example.env")
PROJECT_FILES = (".env", "compose.yaml", ".db-password")
PASSWORD_MOUNT = "/run/secrets/immich-db-password"
UPSTREAM_IMAGES = {
    "immich-server": "ghcr.io/immich-app/immich-server:${IMMICH_VERSION:-release}",
    "immich-machine-learning": "ghcr.io/immich-app/immich-machine-learning:${IMMICH_VERSION:-release}",
    "redis": "docker.io/valkey/valkey:9@sha256:3add1a336a920ea54770a001ab6feb3da5fceea96a40373a3a2cd469b815f0b7",
    "database": "ghcr.io/immich-app/postgres:19-vectorchord1.5.0",
}
IMAGE_TAGS = {
    "immich-server": f"ghcr.io/immich-app/immich-server:{VERSION}",
    "immich-machine-learning": f"ghcr.io/immich-app/immich-machine-learning:{VERSION}",
    "redis": UPSTREAM_IMAGES["redis"].split("@")[0],
    "database": UPSTREAM_IMAGES["database"],
}
SHA256 = re.compile(r"[0-9a-f]{64}")
MAX_ASSET_BYTES = 32768


def services(machine_learning: bool) -> tuple[str, ...]:
    if type(machine_learning) is not bool:
        raise ValueError("Invalid Immich machine learning option")
    if machine_learning:
        return tuple(CONTAINERS)
    return tuple(CONTAINERS)[:-1]


def load_catalog(catalog_dir: Path) -> dict:
    with (catalog_dir / "release.json").open("rb") as catalog_file:
        raw = catalog_file.read(MAX_ASSET_BYTES + 1)
    if len(raw) > MAX_ASSET_BYTES:
        raise ValueError("Immich catalog is too large")
    try:
        catalog = json.loads(raw)
        if (catalog["schema"], catalog["id"], catalog["version"]) != (1, "immich", VERSION):
            raise ValueError("Unexpected Immich catalog version")
        if set(catalog["assets"]) != set(ASSETS) or set(catalog["images"]) != set(CONTAINERS):
            raise ValueError("Unexpected Immich release inventory")
        for name in ASSETS:
            asset = catalog["assets"][name]
            if (asset["url"] != f"{RELEASE_URL}/{name}"
                    or not SHA256.fullmatch(asset["sha256"])
                    or type(asset["bytes"]) is not int
                    or not 0 < asset["bytes"] <= MAX_ASSET_BYTES):
                raise ValueError("Invalid Immich release asset")
        for service, tag in IMAGE_TAGS.items():
            image = catalog["images"][service]
            if not re.fullmatch(re.escape(tag) + r"@sha256:[0-9a-f]{64}", image):
                raise ValueError("Unexpected Immich image reference")
    except (KeyError, TypeError, UnicodeError) as error:
        raise ValueError("Invalid Immich catalog") from error
    return catalog


class ReleaseRedirects(HTTPRedirectHandler):
    max_redirections = 3

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        url = urlsplit(newurl)
        if (url.scheme != "https" or url.hostname not in RELEASE_HOSTS
                or url.username is not None or url.password is not None or url.port not in (None, 443)):
            raise ValueError("Immich release redirected outside GitHub")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def verify_asset(asset: dict, data: bytes) -> str:
    if len(data) != asset["bytes"] or not hmac.compare_digest(
        hashlib.sha256(data).hexdigest(), asset["sha256"],
    ):
        raise ValueError("Immich release asset verification failed")
    return data.decode("utf-8")


def download_asset(asset: dict) -> str:
    opener = build_opener(ProxyHandler({}), ReleaseRedirects())
    try:
        with opener.open(asset["url"], timeout=20) as response:
            data = response.read(asset["bytes"] + 1)
    except (URLError, OSError) as error:
        raise ValueError("Could not download the pinned Immich release asset") from error
    return verify_asset(asset, data)


def replace_once(text: str, old: str, new: str) -> str:
    if text.count(old) != 1:
        raise ValueError("Unexpected Immich release asset layout")
    return text.replace(old, new, 1)


def render_compose(
    upstream: str, images: dict, port: int, machine_learning: bool, installation: str,
    *, model_cache: Path | None = None, owned_network: bool = False,
) -> bytes:
    enabled = services(machine_learning)
    compose = replace_once(upstream, "name: immich\n", f"name: {PROJECT_NAME}\n")
    compose = replace_once(compose, "      - '2283:2283'\n", f"      - '127.0.0.1:{port}:2283'\n")

    if compose.count("    restart: always\n") != len(CONTAINERS):
        raise ValueError("Unexpected Immich restart policy")
    compose = compose.replace("    restart: always\n", '    restart: "no"\n')
    if not machine_learning:
        compose, separator, remaining = compose.partition("\n  immich-machine-learning:\n")
        _, redis_header, remaining = remaining.partition("\n  redis:\n")
        if not separator or not redis_header:
            raise ValueError("Unexpected Immich service layout")
        compose = replace_once(compose + redis_header + remaining, "\nvolumes:\n  model-cache:\n", "")
    elif model_cache is not None:
        compose = replace_once(compose, "      - model-cache:/cache\n",
            "      - type: bind\n"
            "        source: ${MODEL_CACHE_LOCATION}\n"
            "        target: /cache\n"
            "        bind:\n          create_host_path: false\n")
        compose = replace_once(compose, "\nvolumes:\n  model-cache:\n", "")

    compose = replace_once(
        compose,
        "      - /etc/localtime:/etc/localtime:ro\n    env_file:\n",
        "      - /etc/localtime:/etc/localtime:ro\n"
        f"      - ./.db-password:{PASSWORD_MOUNT}:ro\n"
        f"    environment:\n      DB_PASSWORD_FILE: {PASSWORD_MOUNT}\n"
        "    env_file:\n",
    )
    compose = replace_once(
        compose,
        "      POSTGRES_PASSWORD: ${DB_PASSWORD}\n",
        f"      POSTGRES_PASSWORD_FILE: {PASSWORD_MOUNT}\n",
    )
    compose = replace_once(
        compose,
        "      - ${DB_DATA_LOCATION}:/var/lib/postgresql/data\n",
        "      - ${DB_DATA_LOCATION}:/var/lib/postgresql/data\n"
        f"      - ./.db-password:{PASSWORD_MOUNT}:ro\n",
    )

    # Refuse to create a bind source on the system drive if a data mount disappears.
    for variable, target in (("UPLOAD_LOCATION", "/data"), ("DB_DATA_LOCATION", "/var/lib/postgresql/data")):
        compose = replace_once(
            compose, f"      - ${{{variable}}}:{target}\n",
            "      - type: bind\n"
            f"        source: ${{{variable}}}\n"
            f"        target: {target}\n"
            "        bind:\n          create_host_path: false\n",
        )

    for service in enabled:
        name = CONTAINERS[service]
        compose = replace_once(
            compose,
            f"    container_name: {name}\n",
            f"    container_name: {name}\n"
            "    labels:\n"
            '      io.nexora.app: "immich"\n'
            f'      io.nexora.installation: "{installation}"\n',
        )
        compose = replace_once(
            compose, f"    image: {UPSTREAM_IMAGES[service]}\n", f"    image: {images[service]}\n",
        )
    if owned_network:
        if not re.fullmatch(r"[a-f0-9]{32}", installation) or re.search(r"(?m)^networks:", compose):
            raise ValueError("Unexpected Immich network definition")
        compose = (compose.rstrip("\n") + "\n\nnetworks:\n  default:\n"
                   f'    name: "{PROJECT_NAME}-{installation}-default"\n'
                   "    labels:\n"
                   '      io.nexora.app: "immich"\n'
                   f'      io.nexora.installation: "{installation}"\n')
    return compose.encode("utf-8")


def render_env(
    upstream: str, media_path: Path, database_path: Path, machine_learning: bool, timezone: str,
    *, model_cache: Path | None = None,
) -> bytes:
    env = upstream
    for old, new in (
        ("UPLOAD_LOCATION=./library\n", f"UPLOAD_LOCATION='{media_path}'\n"),
        ("DB_DATA_LOCATION=./postgres\n", f"DB_DATA_LOCATION='{database_path}'\n"),
        ("# TZ=Etc/UTC\n", f"TZ={timezone}\n"),
        ("IMMICH_VERSION=v4\n", f"IMMICH_VERSION={VERSION}\n"),
        (
            "# Connection secret for postgres. You should change it to a random password\n"
            "# Please use only the characters `A-Za-z0-9`, without special characters or spaces\n"
            "DB_PASSWORD=postgres\n",
            "# Nexora supplies the database password through a read-only secret file.\n",
        ),
    ):
        env = replace_once(env, old, new)
    if model_cache is not None and machine_learning:
        env += f"MODEL_CACHE_LOCATION='{model_cache}'\n"
    if not machine_learning:
        env += "IMMICH_CONFIG_MACHINE_LEARNING_ENABLED=false\n"
    return env.encode("utf-8")


def read_private_file(path: Path) -> bytes | None:
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(source.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                or stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
            raise ValueError("Immich project file is not private or has unexpected ownership")
        data = source.read(MAX_ASSET_BYTES + 1)
        if len(data) > MAX_ASSET_BYTES:
            raise ValueError("Immich project file is too large")
        return data


def cleanup_preparation(project: Path, installation: str) -> None:
    for path in project.glob(f".nexora-{installation}-*"):
        info = path.lstat()
        if stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o600:
            path.unlink()


def write_new_file(path: Path, data: bytes, installation: str) -> None:
    fd, temporary = tempfile.mkstemp(prefix=f".nexora-{installation}-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as output:
            os.fchmod(output.fileno(), 0o600)
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        os.link(temporary, path)
    finally:
        os.unlink(temporary)
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def validate_options(media_path: Path, database_path: Path, port: int, timezone: str, installation: str) -> None:
    for path in (media_path, database_path):
        if not path.is_absolute() or path == Path("/") or ".." in path.parts or not re.fullmatch(
            r"/[A-Za-z0-9_./+ -]{1,768}", str(path)
        ):
            raise ValueError("Invalid Immich storage path")
    if (media_path == database_path or media_path in database_path.parents
            or database_path in media_path.parents):
        raise ValueError("Immich requires separate media and database paths")
    if type(port) is not int or not 1024 <= port <= 65535:
        raise ValueError("Invalid Immich loopback port")
    if not re.fullmatch(r"[A-Za-z0-9_+/-]{1,96}", timezone) or timezone.startswith("/"):
        raise ValueError("Invalid Immich time zone")
    try:
        ZoneInfo(timezone)
    except (ValueError, ZoneInfoNotFoundError) as error:
        raise ValueError("Unknown Immich time zone") from error
    if not re.fullmatch(r"[0-9a-f]{32}", installation):
        raise ValueError("Invalid Immich installation ID")


def prepare_release(
    catalog_dir: Path, project_dir: Path, media_path: Path, database_path: Path,
    port: int, machine_learning: bool, timezone: str, installation: str, progress=None,
    *, model_cache: Path | None = None, download_progress=None,
) -> None:
    """Prepare immutable project inputs inside the worker's locked project directory."""
    validate_options(media_path, database_path, port, timezone, installation)
    if model_cache is not None:
        validate_options(media_path, model_cache, port, timezone, installation)
        validate_options(database_path, model_cache, port, timezone, installation)
        if model_cache == project_dir or project_dir in model_cache.parents or model_cache in project_dir.parents:
            raise ValueError("Immich requires separate configuration and model cache directories")
    info = project_dir.lstat()
    if (not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid()
            or stat.S_IMODE(info.st_mode) != 0o700):
        raise ValueError("Immich project directory must be private")
    catalog = load_catalog(catalog_dir)
    assets = [catalog["assets"][name] for name in ASSETS]
    total = sum(asset["bytes"] for asset in assets)
    downloaded = 0
    verified = []
    for asset in assets:
        verified.append(download_asset(asset))
        downloaded += asset["bytes"]
        if download_progress is not None:
            download_progress(downloaded, total)
    upstream_compose, upstream_env = verified
    compose = render_compose(upstream_compose, catalog["images"], port, machine_learning, installation,
                             model_cache=model_cache, owned_network=True)

    cleanup_preparation(project_dir, installation)
    env_path, compose_path, password_path = (project_dir / name for name in PROJECT_FILES)
    existing_env = read_private_file(env_path)
    existing_compose = read_private_file(compose_path)
    existing_password = read_private_file(password_path)
    if existing_compose is not None and (existing_compose != compose or existing_env is None):
        raise ValueError("Immich project settings unexpectedly changed")
    if existing_password is None and (existing_env is not None or existing_compose is not None):
        raise ValueError("Immich database secret is missing")
    if existing_password is not None and not re.fullmatch(rb"[0-9a-f]{48}", existing_password):
        raise ValueError("Immich database secret is invalid")

    env = render_env(upstream_env, media_path, database_path, machine_learning, timezone, model_cache=model_cache)
    if existing_env is not None and existing_env != env:
        raise ValueError("Immich project settings unexpectedly changed")

    if existing_password is None:
        if progress is not None:
            progress("credentials", "Generating the private PostgreSQL credential.")
        write_new_file(password_path, secrets.token_hex(24).encode("ascii"), installation)
    if existing_env is None:
        write_new_file(env_path, env, installation)
    if existing_compose is None:
        write_new_file(compose_path, compose, installation)
