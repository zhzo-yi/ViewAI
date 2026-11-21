"""Render the annotated timed-chunk cases as MP4 using Windows speech and FFmpeg."""
import argparse
import json
import shutil
import subprocess
import wave
from pathlib import Path


def run(command, folder):
    subprocess.run(command, cwd=folder, check=True)


def build(cases, folder, ffmpeg):
    folder.mkdir(parents=True, exist_ok=True)
    font = Path("C:/Windows/Fonts/arial.ttf")
    shutil.copyfile(font, folder / "fixture-font.ttf")
    synthesize = r'''
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Speech
$voice = New-Object System.Speech.Synthesis.SpeechSynthesizer
$mandarin = $voice.GetInstalledVoices() | Where-Object {
    $_.Enabled -and $_.VoiceInfo.Culture.Name -eq 'zh-CN'
} | Select-Object -First 1
if (-not $mandarin) { throw 'A Mandarin Windows speech voice is required.' }
$voice.SelectVoice($mandarin.VoiceInfo.Name)
foreach ($clip in (Get-Content -LiteralPath 'speech.json' -Encoding utf8 -Raw | ConvertFrom-Json)) {
    $voice.SetOutputToWaveFile([IO.Path]::GetFullPath($clip.path))
    $voice.Speak($clip.text)
    $voice.SetOutputToNull()
}
'''
    speech_spec = [{"path": f"{case['id']}-{sec}.wav", "text": text}
                   for case in cases for sec, text in case["speech"]]
    spec_path = folder / "speech.json"
    spec_path.write_text(json.dumps(speech_spec, ensure_ascii=False), encoding="utf-8")
    run(["powershell", "-NoProfile", "-NonInteractive", "-Command", synthesize], folder)

    for case in cases:
        name, duration = case["id"], case["duration"]
        wav_path = folder / f"{name}.wav"
        audio = bytearray(duration * 32_000)
        for sec, _ in case["speech"]:
            command = [ffmpeg, "-v", "error", "-i", f"{name}-{sec}.wav", "-ac", "1",
                       "-ar", "16000", "-f", "s16le", "-"]
            pcm = subprocess.check_output(command, cwd=folder)
            start = sec * 32_000
            audio[start:start + len(pcm)] = pcm
        with wave.open(str(wav_path), "wb") as handle:
            handle.setparams((1, 2, 16_000, 0, "NONE", "not compressed"))
            handle.writeframes(audio)

        frames = [(0, ""), *case["frames"]]
        ends = [sec for sec, _ in frames[1:]] + [duration]
        inputs, filters = [], []
        for index, ((second, label), end) in enumerate(zip(frames, ends)):
            background, ink = ("black", "white") if index % 2 == 0 else ("white", "black")
            inputs += ["-f", "lavfi", "-i", f"color={background}:s=640x360:r=10:d={end-second}"]
            if label:
                filters.append(f"[{index}:v]drawtext=fontfile=fixture-font.ttf:text='{label}':"
                               f"fontsize=52:fontcolor={ink}:x=(w-tw)/2:y=(h-th)/2[v{index}]")
            else:
                filters.append(f"[{index}:v]null[v{index}]")
        filters.append("".join(f"[v{i}]" for i in range(len(frames)))
                       + f"concat=n={len(frames)}:v=1:a=0[v]")
        run([ffmpeg, "-v", "error", "-y", *inputs, "-i", str(wav_path), "-filter_complex", ";".join(filters),
             "-map", "[v]", "-map", f"{len(inputs)//4}:a:0", "-c:v", "libx264", "-pix_fmt", "yuv420p",
             "-c:a", "aac", f"{name}.mp4"], folder)
        print(f"Built {name}.mp4 ({duration}s)", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    args = parser.parse_args()
    manifest = Path(__file__).with_name("timed-chunk-cases.json")
    build(json.loads(manifest.read_text(encoding="utf-8")), args.output.resolve(), args.ffmpeg)
