#!/usr/bin/env python3
"""Check whether a newer MTG Arena client version is available than the pinned profile."""
import argparse
import json
import re
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LAYOUT_PATH = ROOT / "native/macos/arena-memory-layout.json"
ITUNES_LOOKUP_URL = "https://itunes.apple.com/lookup?bundleId=com.wizards.mtga"
BUNDLE_ID = "com.wizards.mtga"
USER_AGENT = "FirstPick release sync (+https://github.com/francescolofranco-dev/first-pick)"


def parse_version(value: str) -> tuple[int, ...]:
    """Parse a dotted numeric client version string into an integer tuple."""
    text = value.strip() if isinstance(value, str) else ""
    if not re.fullmatch(r"\d+(?:\.\d+)+", text):
        raise ValueError(f"Invalid client version: {value!r}")
    return tuple(int(part) for part in text.split("."))


def read_pinned_version(layout_path: Path = LAYOUT_PATH) -> str:
    """Read and validate the pinned Arena app_version from the layout profile."""
    profile = json.loads(layout_path.read_text(encoding="utf-8"))
    version = profile.get("app_version")
    parse_version(version)
    return version.strip()


def extract_itunes_release(payload: dict) -> dict:
    """Extract the matching com.wizards.mtga version and release date from iTunes Lookup JSON."""
    results = payload.get("results")
    if not isinstance(results, list):
        raise ValueError("Missing results list in iTunes lookup response")
    for entry in results:
        if isinstance(entry, dict) and entry.get("bundleId") == BUNDLE_ID:
            version = entry.get("version")
            parse_version(version)
            release_date = entry.get("currentVersionReleaseDate") or ""
            return {"version": version.strip(), "release_date": str(release_date).strip()}
    raise ValueError(f"Bundle {BUNDLE_ID} not found in iTunes lookup response")


def fetch_itunes_release(url: str = ITUNES_LOOKUP_URL) -> dict:
    """Fetch the latest public com.wizards.mtga release metadata from Apple's lookup API."""
    request = urllib.request.Request(url, headers={
        "User-Agent": USER_AGENT,
        "Accept": "application/json",
    })
    with urllib.request.urlopen(request, timeout=25) as response:
        payload = json.loads(response.read().decode("utf-8"))
    return extract_itunes_release(payload)


def check_client_update(pinned_version: str, release: dict) -> dict:
    """Compare the detected client release against FirstPick's pinned layout version."""
    latest_version = release["version"]
    update_available = parse_version(latest_version) > parse_version(pinned_version)
    return {
        "pinned_version": pinned_version,
        "latest_version": latest_version,
        "release_date": release.get("release_date", ""),
        "update_available": update_available,
        "issue_title": f"Arena client update: {latest_version}",
    }


def format_issue_body(result: dict, owner: str = "francescolofranco-dev") -> str:
    """Format the GitHub Issue body alerting the maintainer about a new Arena client build."""
    release_line = f"- **Release date:** {result['release_date']}\n" if result.get("release_date") else ""
    return (
        f"@{owner} A new MTG Arena client release was detected.\n\n"
        f"- **Detected version:** `{result['latest_version']}`\n"
        f"- **Pinned FirstPick profile:** `{result['pinned_version']}`\n"
        f"{release_line}\n"
        "FirstPick's live macOS overlay fails closed on unverified Arena builds "
        "(`\"This Arena build is not supported yet. The overlay is paused.\"`), "
        "while log-based draft tracking continues to work normally.\n\n"
        "### Update checklist\n"
        "1. Update MTG Arena on macOS to the new build.\n"
        "2. Check compatibility and update `native/macos/arena-memory-layout.json`:\n"
        "   ```bash\n"
        "   python3 scripts/verify-arena-layout.py\n"
        "   ```\n"
        "3. Bump `VERSION`, run `./gradlew runProduction` to test, sign, and restart FirstPick, "
        "and verify `~/Applications/FirstPick.app/Contents/Helpers/arena-memory --inspect` reports `supported`.\n"
        "4. Commit and push to `main`.\n"
    )


def write_github_outputs(path: Path, result: dict) -> None:
    """Write single-line key=value pairs to GITHUB_OUTPUT."""
    fields = {
        "update_available": "true" if result["update_available"] else "false",
        "pinned_version": result["pinned_version"],
        "latest_version": result["latest_version"],
        "release_date": result["release_date"],
        "issue_title": result["issue_title"],
    }
    lines = []
    for key, value in fields.items():
        if "\n" in value or "\r" in value:
            raise ValueError(f"Output field {key} contains an unexpected newline")
        lines.append(f"{key}={value}")
    with path.open("a", encoding="utf-8") as handle:
        handle.write("\n".join(lines) + "\n")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--layout", type=Path, default=LAYOUT_PATH, help="Path to arena-memory-layout.json")
    parser.add_argument("--github-output", type=Path, help="Optional GITHUB_OUTPUT file to append outputs to")
    parser.add_argument("--body-file", type=Path, help="Optional Markdown file path for the formatted issue body")
    parser.add_argument("--owner", default="francescolofranco-dev", help="GitHub handle to mention in the issue body")
    args = parser.parse_args()

    pinned = read_pinned_version(args.layout)
    release = fetch_itunes_release()
    result = check_client_update(pinned, release)
    if args.github_output:
        write_github_outputs(args.github_output, result)
    if args.body_file:
        args.body_file.parent.mkdir(parents=True, exist_ok=True)
        args.body_file.write_text(format_issue_body(result, owner=args.owner), encoding="utf-8")
    print(json.dumps(result))


if __name__ == "__main__":
    main()
