"""Generate ElevatorVision_update.json for the existing v2.2 GitHub release."""

import argparse
import hashlib
import json
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk_dir", type=Path, help="Gradle release APK output directory")
    parser.add_argument("output_dir", type=Path, help="Directory for ElevatorVision_update.json")
    parser.add_argument("--notes", default="", help="Short text displayed by the app")
    args = parser.parse_args()

    metadata = json.loads((args.apk_dir / "output-metadata.json").read_text(encoding="utf-8"))
    app_id, elements = metadata["applicationId"], metadata["elements"]
    if app_id != "com.example.elevatorvision.v2" or metadata["variantName"] != "release" or len(elements) != 1:
        parser.error("Expected one ElevatorVision v2 release APK.")
    output = elements[0]
    apk = args.apk_dir / output["outputFile"]
    size = apk.stat().st_size
    with apk.open("rb") as stream:
        checksum = hashlib.file_digest(stream, "sha256").hexdigest()
    if not 0 < size <= 150 * 1024 * 1024:
        parser.error("The APK is outside the update downloader's size limit.")

    payload = {
        "applicationId": app_id,
        "versionCode": output["versionCode"],
        "size": size,
        "sha256": checksum,
        "notes": args.notes[:300],
    }
    args.output_dir.mkdir(parents=True, exist_ok=True)
    destination = args.output_dir / "ElevatorVision_update.json"
    destination.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(destination)


if __name__ == "__main__":
    main()
