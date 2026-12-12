#!/usr/bin/env python3
"""Genera el catálogo local de módulos y sus paquetes zip reproducibles."""

import argparse
import hashlib
import io
import json
import posixpath
import re
import struct
import sys
import zipfile
import zlib
from pathlib import Path
from pathlib import PurePosixPath

ROOT = Path(__file__).resolve().parents[1]
MODULES_DIR = ROOT / "modules"
ASSET_CATALOG_DIR = ROOT / "android" / "app" / "src" / "main" / "assets" / "catalog"
FIXED_ZIP_DATE = (1980, 1, 1, 0, 0, 0)
ICON_SIZE = 256

MODULE_ID_RE = re.compile(r"^[a-z][a-z0-9_]{1,23}$")
MCP_TOOL_RE = re.compile(r"^[a-z][a-z0-9_]{1,31}$")
HOST_LABEL_RE = re.compile(r"^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
SUPPORTED_PERMISSIONS = {
    "gps",
    "kv_storage",
    "mqtt",
    "invoke_scripts",
    "notifications",
    "bus",
    "network",
}
ROADMAP_PERMISSIONS = {
    "ui_automation",
    "headless_browser",
    "local_ai",
    "widgets",
}
KNOWN_PERMISSIONS = SUPPORTED_PERMISSIONS | ROADMAP_PERMISSIONS
TEXT_EXTENSIONS = {
    ".css",
    ".csv",
    ".html",
    ".js",
    ".json",
    ".md",
    ".py",
    ".txt",
    ".xml",
    ".yaml",
    ".yml",
}


class CatalogError(ValueError):
    pass


def _error(message):
    raise CatalogError(message)


def _require_string(mapping, key, context):
    value = mapping.get(key)
    if not isinstance(value, str) or not value.strip():
        _error(f"{context}: '{key}' debe ser un string no vacío")
    return value


def _valid_hostname(hostname):
    if not hostname or len(hostname) > 253 or hostname.startswith(".") or hostname.endswith("."):
        return False
    if any(char.isspace() or char in "/\\?#@:" for char in hostname):
        return False
    labels = hostname.split(".")
    return all(len(label) <= 63 and HOST_LABEL_RE.fullmatch(label) for label in labels)


def _valid_network_host_pattern(pattern):
    if not pattern or len(pattern) > 255:
        return False
    if pattern.startswith("*."):
        return _valid_hostname(pattern[2:])
    return "*" not in pattern and _valid_hostname(pattern)


def validate_manifest(manifest, module_dir):
    """Valida las mismas reglas de manifiesto que aplica el instalador Kotlin."""
    context = module_dir.name
    if not isinstance(manifest, dict):
        _error(f"{context}: manifest.json debe ser un objeto")

    module_id = _require_string(manifest, "id", context)
    if not MODULE_ID_RE.fullmatch(module_id) or "__" in module_id:
        _error(f"{context}: id inválido '{module_id}'")

    module_type = _require_string(manifest, "type", context)
    if module_type not in {"app", "script"}:
        _error(f"{context}: type debe ser 'app' o 'script'")

    _require_string(manifest, "name", context)
    _require_string(manifest, "version", context)
    _require_string(manifest, "description", context)

    entrypoint = _require_string(manifest, "entrypoint", context)
    _validate_entrypoint(entrypoint, module_dir, context)

    permissions = manifest.get("permissions", [])
    if not isinstance(permissions, list) or any(not isinstance(item, str) for item in permissions):
        _error(f"{context}: permissions debe ser una lista de strings")
    unknown = sorted(set(permissions) - KNOWN_PERMISSIONS)
    if unknown:
        _error(f"{context}: permisos desconocidos: {', '.join(unknown)}")

    preinstall = manifest.get("preinstall", False)
    if not isinstance(preinstall, bool):
        _error(f"{context}: preinstall debe ser booleano")

    background = manifest.get("background", False)
    if not isinstance(background, bool):
        _error(f"{context}: background debe ser booleano")

    network_hosts = manifest.get("network_hosts", [])
    if not isinstance(network_hosts, list) or len(network_hosts) > 20:
        _error(f"{context}: network_hosts debe ser una lista de hasta 20 hosts")
    normalized_hosts = []
    for index, host in enumerate(network_hosts):
        if not isinstance(host, str):
            _error(f"{context}: network_hosts[{index}] debe ser un string")
        normalized = host.strip().lower()
        if not _valid_network_host_pattern(normalized):
            _error(f"{context}: network_hosts[{index}] no es un hostname válido")
        if normalized not in normalized_hosts:
            normalized_hosts.append(normalized)
    if normalized_hosts != network_hosts:
        manifest["network_hosts"] = normalized_hosts

    mcp_tools = manifest.get("mcp_tools", [])
    if not isinstance(mcp_tools, list):
        _error(f"{context}: mcp_tools debe ser una lista")
    for index, tool in enumerate(mcp_tools):
        if not isinstance(tool, dict):
            _error(f"{context}: mcp_tools[{index}] debe ser un objeto")
        tool_name = tool.get("name")
        if (
            not isinstance(tool_name, str)
            or not MCP_TOOL_RE.fullmatch(tool_name)
            or "__" in tool_name
        ):
            _error(f"{context}: mcp_tools[{index}].name inválido")

    return manifest


def _validate_entrypoint(entrypoint, module_dir, context):
    if "\\" in entrypoint or any(ord(char) < 32 for char in entrypoint):
        _error(f"{context}: entrypoint contiene caracteres inválidos")
    path = PurePosixPath(entrypoint)
    if path.is_absolute() or ".." in path.parts:
        _error(f"{context}: entrypoint sale del paquete")
    normalized = posixpath.normpath(entrypoint)
    if normalized != entrypoint or not path.parts or path.parts[0] != "src":
        _error(f"{context}: entrypoint debe estar dentro de src/")
    candidate = module_dir.joinpath(*path.parts)
    if not candidate.is_file() or candidate.is_symlink():
        _error(f"{context}: entrypoint no existe: {entrypoint}")


def normalize_file_bytes(path):
    data = path.read_bytes()
    if path.suffix.lower() in TEXT_EXTENSIONS:
        data = data.replace(b"\r\n", b"\n").replace(b"\r", b"\n")
    return data


def canonical_manifest_bytes(manifest):
    return (
        json.dumps(manifest, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n"
    ).encode("utf-8")


def png_chunk(chunk_type, payload):
    return (
        struct.pack("!I", len(payload))
        + chunk_type
        + payload
        + struct.pack("!I", zlib.crc32(chunk_type + payload) & 0xFFFFFFFF)
    )


def solid_icon_png(module_id, size=ICON_SIZE):
    digest = hashlib.sha256(module_id.encode("utf-8")).digest()
    rgb = bytes((80 + digest[0] % 120, 80 + digest[1] % 120, 80 + digest[2] % 120))
    scanline = b"\x00" + rgb * size
    raw = scanline * size
    ihdr = struct.pack("!IIBBBBB", size, size, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + png_chunk(b"IHDR", ihdr)
        + png_chunk(b"IDAT", zlib.compress(raw, 9))
        + png_chunk(b"IEND", b"")
    )


def validate_icon(icon_path, module_id):
    data = icon_path.read_bytes()
    if len(data) < 33 or not data.startswith(b"\x89PNG\r\n\x1a\n"):
        _error(f"{module_id}: icon.png debe ser un PNG válido")
    width, height = struct.unpack("!II", data[16:24])
    if width != ICON_SIZE or height != ICON_SIZE:
        _error(f"{module_id}: icon.png debe ser de {ICON_SIZE}x{ICON_SIZE} px")
    return data


def zip_file_bytes(entries):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name, data in entries:
            info = zipfile.ZipInfo(name, FIXED_ZIP_DATE)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = 0o644 << 16
            archive.writestr(info, data)
    return output.getvalue()


def src_entries(module_dir):
    src_root = module_dir / "src"
    if not src_root.is_dir():
        _error(f"{module_dir.name}: falta el directorio src/")
    entries = []
    for path in sorted(src_root.rglob("*"), key=lambda item: item.relative_to(module_dir).as_posix()):
        if path.is_dir():
            continue
        if path.is_symlink() or not path.is_file():
            _error(f"{module_dir.name}: entrada inválida en src/: {path}")
        relative = path.relative_to(module_dir).as_posix()
        entries.append((relative, normalize_file_bytes(path)))
    return entries


def build_expected_files():
    if not MODULES_DIR.is_dir():
        _error("no existe el directorio modules/")

    expected = {}
    packages = []
    module_dirs = sorted((path for path in MODULES_DIR.iterdir() if path.is_dir()), key=lambda item: item.name)
    for module_dir in module_dirs:
        manifest_path = module_dir / "manifest.json"
        if not manifest_path.is_file():
            _error(f"{module_dir.name}: falta manifest.json")
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            _error(f"{module_dir.name}: manifest.json inválido: {exc}")
        manifest = validate_manifest(manifest, module_dir)

        module_id = manifest["id"]
        icon_path = module_dir / "icon.png"
        if icon_path.is_file():
            icon_bytes = validate_icon(icon_path, module_id)
        else:
            icon_bytes = solid_icon_png(module_id)

        zip_entries = [
            ("manifest.json", canonical_manifest_bytes(manifest)),
            ("icon.png", icon_bytes),
        ]
        zip_entries.extend(src_entries(module_dir))
        archive = zip_file_bytes(zip_entries)
        digest = hashlib.sha256(archive).hexdigest()
        filename = f"{module_id}-{manifest['version']}.zip"
        relative_zip = f"packages/{filename}"
        expected[relative_zip] = archive

        packages.append(
            {
                "id": module_id,
                "name": manifest["name"],
                "type": manifest["type"],
                "version": manifest["version"],
                "description": manifest["description"],
                "size_bytes": len(archive),
                "sha256": digest,
                "file": relative_zip,
                "preinstall": bool(manifest.get("preinstall", False)),
            }
        )

    catalog = {"schema_version": 1, "packages": packages}
    expected["catalog.json"] = (
        json.dumps(catalog, ensure_ascii=False, sort_keys=True, indent=2) + "\n"
    ).encode("utf-8")
    return expected


def write_expected_files(expected):
    packages_dir = ASSET_CATALOG_DIR / "packages"
    packages_dir.mkdir(parents=True, exist_ok=True)
    expected_zips = {Path(name).name for name in expected if name.startswith("packages/")}
    for existing in packages_dir.glob("*.zip"):
        if existing.name not in expected_zips:
            existing.unlink()
    for relative, data in sorted(expected.items()):
        target = ASSET_CATALOG_DIR / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        if not target.is_file() or target.read_bytes() != data:
            target.write_bytes(data)


def actual_files():
    actual = {}
    catalog_path = ASSET_CATALOG_DIR / "catalog.json"
    if catalog_path.is_file():
        actual["catalog.json"] = catalog_path.read_bytes()
    packages_dir = ASSET_CATALOG_DIR / "packages"
    if packages_dir.is_dir():
        for path in sorted(packages_dir.glob("*.zip")):
            actual[f"packages/{path.name}"] = path.read_bytes()
    return actual


def check_expected_files(expected):
    actual = actual_files()
    expected_names = set(expected)
    actual_names = set(actual)
    missing = sorted(expected_names - actual_names)
    extra = sorted(actual_names - expected_names)
    different = sorted(name for name in expected_names & actual_names if expected[name] != actual[name])
    for name in missing:
        print(f"falta {name}", file=sys.stderr)
    for name in extra:
        print(f"sobra {name}", file=sys.stderr)
    for name in different:
        print(f"contenido distinto en {name}", file=sys.stderr)
    return not missing and not extra and not different


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--check",
        action="store_true",
        help="verifica que catalog.json y los zips commiteados coincidan byte a byte",
    )
    args = parser.parse_args(argv)

    try:
        expected = build_expected_files()
        if args.check:
            if not check_expected_files(expected):
                print("el catálogo empaquetado no está actualizado", file=sys.stderr)
                return 1
            print("catálogo empaquetado actualizado")
            return 0
        write_expected_files(expected)
        print(f"catálogo generado en {ASSET_CATALOG_DIR.relative_to(ROOT).as_posix()}")
        return 0
    except CatalogError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
