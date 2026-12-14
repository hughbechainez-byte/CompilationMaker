"""Generate local QA media with predeclared ground truth. No real video or network."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

STATES = (1, 2, 3, 4)
TRANSITIONS_MS = (30_000, 75_000, 110_000)
RAW_WINDOWS_MS = ((20_000, 60_000), (65_000, 105_000), (100_000, 130_000))
MERGED_WINDOWS_MS = ((20_000, 60_000), (65_000, 130_000))
CASES = (("synthetic-exact-gop60", 60, True),
         ("synthetic-long-gop600", 600, True),
         ("synthetic-no-audio", 60, False))


def checksum(path: Path) -> str:
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def generate(output: Path, font: Path) -> None:
    output.mkdir(parents=True, exist_ok=False)
    shutil.copyfile(font, output / "fixture-font.ttf")
    bounds = (0, *(t // 1000 for t in TRANSITIONS_MS), 130)
    filters = ",".join(
        f"drawtext=fontfile=fixture-font.ttf:text={state}:fontsize=46:"
        f"fontcolor=white:x=36:y=28:enable='gte(t,{start})*lt(t,{end})'"
        for state, start, end in zip(STATES, bounds, bounds[1:])
    )
    for name, gop, audio in CASES:
        filename = f"{name}.mp4"
        source = ["-f", "lavfi", "-i", "color=c=0x202020:s=582x328:r=60:d=130"]
        audio_args = (["-f", "lavfi", "-i", "sine=frequency=700:sample_rate=48000:duration=130",
                       "-c:a", "aac", "-b:a", "96k"] if audio else ["-an"])
        subprocess.run(
            ["ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin", "-n", *source, *audio_args,
             "-vf", filters, "-c:v", "libx264", "-preset", "ultrafast", "-threads", "2",
             "-pix_fmt", "yuv420p", "-g", str(gop), "-keyint_min", str(gop),
             "-sc_threshold", "0", "-t", "130", "-movflags", "+faststart", filename],
            cwd=output, check=True,
        )
        media = json.loads(subprocess.check_output(
            ["ffprobe", "-v", "error", "-show_entries",
             "stream=codec_type,codec_name,width,height,r_frame_rate,duration:format=duration,size",
             "-of", "json", filename], cwd=output,
        ))
        assert [track["codec_type"] for track in media["streams"]] == (
            ["video", "audio"] if audio else ["video"]
        )
        assert float(media["format"]["duration"]) == 130.0
        manifest = {
            "fixtureId": name,
            "sha256": checksum(output / filename),
            "fontSha256": checksum(font),
            "gopFrames": gop,
            "media": media,
            "roiXYWH": [20, 14, 90, 82],
            "expectedStates": STATES,
            "expectedTransitionMs": TRANSITIONS_MS,
            "expectedRawWindowsMs": RAW_WINDOWS_MS,
            "expectedMergedWindowsMs": MERGED_WINDOWS_MS,
            "runtimeScanVerified": False,
        }
        (output / f"{name}.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="New directory; refuses overwrite")
    parser.add_argument("--font", type=Path, required=True, help="Local font, e.g. Arial or DejaVu Sans")
    args = parser.parse_args()
    generate(args.output.resolve(), args.font.resolve())
