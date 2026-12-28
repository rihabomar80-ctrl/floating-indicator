import glob, json, re, subprocess
from faster_whisper import WhisperModel
from google import genai
from PIL import Image

W, H, FPS, FADE = 1080, 1920, 30, 0.4


def transcribe(audio):
    model = WhisperModel("small", device="cpu", compute_type="int8")
    segments, _ = model.transcribe(audio, word_timestamps=True)
    return [{"text": w.word.strip(), "start": w.start, "end": w.end}
            for seg in segments for w in seg.words]


def make_plan(images, words, duration):
    content = []
    for i, path in enumerate(images):
        im = Image.open(path).convert("RGB")
        im.thumbnail((768, 768))
        content += [f"Image {i}:", im]
    script = " ".join(f"[{w['start']:.2f}] {w['text']}" for w in words)
    content.append(
        f"You are a professional short-video editor. Narration with timestamps:\n{script}\n"
        f"Total duration: {duration:.2f}s. Choose which image appears when, matching the story. "
        "Put the strongest image first. Each shot lasts 1.5 to 5 seconds; images may repeat. "
        'Reply with JSON only: [{"image": 0, "start": 0.0, "motion": "in" or "out"}]')
    reply = genai.Client().models.generate_content(
        model="gemini-3.8-flash", contents=content,
        config={"response_mime_type": "application/json"})
    plan = json.loads(re.search(r"\[.*\]", reply.text, re.S).group())
    plan.sort(key=lambda s: s["start"])
    clean = []
    for s in plan:
        if 0 <= s["image"] < len(images) and s["start"] < duration - 0.5:
            if not clean or s["start"] - clean[-1]["start"] >= 0.8:
                clean.append(s)
    clean[0]["start"] = 0
    return clean


def ass_time(t):
    cs = int(round(t * 100))
    return f"{cs // 360000}:{cs // 6000 % 60:02}:{cs // 100 % 60:02}.{cs % 100:02}"


def write_captions(words, path):
    head = f"""[Script Info]
ScriptType: v4.00+
PlayResX: {W}
PlayResY: {H}

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, Bold, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: S,Noto Sans,78,&H00FFFFFF,&H00000000,-1,1,5,2,2,80,80,500,-1

[Events]
Format: Layer, Start, End, Style, Text
"""
    lines = []
    for i in range(0, len(words), 4):
        group = words[i:i + 4]
        texts = [w["text"].replace("{", "").replace("}", "") for w in group]
        # Arabic: no per-word color, it can break right-to-left order
        if re.search(r"[\u0600-\u06FF]", " ".join(texts)):
            lines.append((group[0]["start"], group[-1]["end"], " ".join(texts)))
            continue
        for j, w in enumerate(group):
            end = group[j + 1]["start"] if j + 1 < len(group) else w["end"]
            styled = [f"{{\\c&H00FFFF&}}{t}{{\\c&HFFFFFF&}}" if k == j else t for k, t in enumerate(texts)]
            lines.append((w["start"], end, " ".join(styled)))
    with open(path, "w", encoding="utf-8") as f:
        f.write(head)
        for start, end, text in lines:
            f.write(f"Dialogue: 0,{ass_time(start)},{ass_time(end)},S,{text}\n")


def render(images, plan, words, audio, duration, out):
    write_captions(words, "captions.ass")
    cmd, filters = ["ffmpeg", "-y", "-v", "error"], []
    for i, shot in enumerate(plan):
        end = plan[i + 1]["start"] + FADE if i + 1 < len(plan) else duration
        n = max(1, round((end - shot["start"]) * FPS))
        cmd += ["-i", images[shot["image"]]]
        z = f"1+0.12*on/{n}" if shot.get("motion") != "out" else f"1.12-0.12*on/{n}"
        filters.append(
            f"[{i}:v]scale={W*2}:{H*2}:force_original_aspect_ratio=increase,crop={W*2}:{H*2},"
            f"zoompan=z='{z}':x='iw/2-iw/zoom/2':y='ih/2-ih/zoom/2':d={n}:s={W}x{H}:fps={FPS},"
            f"setsar=1,format=yuv420p[v{i}]")
    last = "v0"
    for i in range(1, len(plan)):
        filters.append(f"[{last}][v{i}]xfade=transition=fade:duration={FADE}:offset={plan[i]['start']:.3f}[x{i}]")
        last = f"x{i}"
    filters.append(f"[{last}]ass=captions.ass[video]")
    cmd += ["-i", audio, "-filter_complex", ";".join(filters),
            "-map", "[video]", "-map", f"{len(plan)}:a", "-t", f"{duration:.3f}",
            "-c:v", "libx264", "-crf", "20", "-c:a", "aac", out]
    subprocess.run(cmd, check=True)


def main():
    audio = glob.glob("input/audio.*")[0]
    images = sorted(p for p in glob.glob("input/*") if p.lower().endswith((".jpg", ".jpeg", ".png", ".webp")))
    duration = float(subprocess.check_output(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", audio]))
    words = transcribe(audio)
    plan = make_plan(images, words, duration)
    print(json.dumps(plan, indent=1))
    render(images, plan, words, audio, duration, "output.mp4")


if __name__ == "__main__":
    main()
