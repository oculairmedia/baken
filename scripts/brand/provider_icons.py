#!/usr/bin/env python3
"""Regenerates the provider logos in sharedUI (com.letta.mobile.ui.providers.icons) from upstream SVGs.

Usage: provider_icons.py LOBE_ICONS_DIR SIMPLE_ICONS_DIR OUT_DIR
  LOBE_ICONS_DIR    the icons/ folder of the @lobehub/icons-static-svg npm package (1.107.0)
  SIMPLE_ICONS_DIR  the icons/ folder of the simple-icons npm package (16.39.0)
  OUT_DIR           sharedUI/src/commonMain/kotlin/com/letta/mobile/ui/providers/icons

Upstream path data packs arc flags without separators ("a1 1 0 01-1 1") and repeats commands
implicitly. Compose's PathParser drops an implicitly repeated arc whose flags are packed, so the
logo draws garbled. Every path is rewritten with one explicit command per segment and spaced
arguments, which parses the same everywhere; ProviderIconGeometryTest guards it.
"""
import re
import sys
from dataclasses import dataclass
from pathlib import Path

ARG_COUNTS = {"m": 2, "l": 2, "h": 1, "v": 1, "c": 6, "s": 4, "q": 4, "t": 2, "a": 7, "z": 0}
ARC_FLAG_INDEXES = (3, 4)
NUMBER = re.compile(r"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")
SEPARATORS = " ,\t\n"
LINE_WIDTH = 108

# Kotlin val, display name, icon set, SVG file name (without .svg).
ICONS = [
    ("Anthropic", "Anthropic", "lobe", "anthropic"), ("Azure", "Azure", "lobe", "azure"),
    ("Baseten", "Baseten", "lobe", "baseten"), ("Bedrock", "Amazon Bedrock", "lobe", "bedrock"),
    ("Cerebras", "Cerebras", "lobe", "cerebras"), ("Cloudflare", "Cloudflare", "lobe", "cloudflare"),
    ("Cohere", "Cohere", "lobe", "cohere"), ("DeepSeek", "DeepSeek", "lobe", "deepseek"),
    ("Fireworks", "Fireworks", "lobe", "fireworks"), ("Gemini", "Gemini", "lobe", "gemini"),
    ("GitHubCopilot", "GitHub Copilot", "lobe", "githubcopilot"), ("Groq", "Groq", "lobe", "groq"),
    ("HuggingFace", "Hugging Face", "lobe", "huggingface"), ("Kimi", "Kimi", "lobe", "kimi"),
    ("LmStudio", "LM Studio", "lobe", "lmstudio"), ("MiniMax", "MiniMax", "lobe", "minimax"),
    ("Mistral", "Mistral", "lobe", "mistral"), ("Moonshot", "Moonshot", "lobe", "moonshot"),
    ("Nvidia", "NVIDIA", "lobe", "nvidia"), ("Ollama", "Ollama", "lobe", "ollama"),
    ("OpenAi", "OpenAI", "lobe", "openai"), ("OpenRouter", "OpenRouter", "lobe", "openrouter"),
    ("Perplexity", "Perplexity", "lobe", "perplexity"), ("Qwen", "Qwen", "lobe", "qwen"),
    ("SambaNova", "SambaNova", "lobe", "sambanova"), ("Together", "Together AI", "lobe", "together"),
    ("VertexAi", "Vertex AI", "lobe", "vertexai"), ("Xai", "xAI", "lobe", "xai"), ("Zai", "Z.ai", "lobe", "zai"),
    ("Ling", "Ling", "lobe", "ling"), ("OpenCode", "OpenCode", "lobe", "opencode"),
    ("TypeSafe", "TypeSafe AI", "lobe", "typesafeai"),
    ("Vercel", "Vercel", "simple", "vercel"), ("Xiaomi", "Xiaomi", "simple", "xiaomi"),
]
SOURCES = {
    "lobe": "lobe-icons 1.107.0 (MIT, https://github.com/lobehub/lobe-icons)",
    "simple": "Simple Icons 16.39.0 (CC0-1.0, https://github.com/simple-icons/simple-icons)",
}


class PathCursor:
    """Reads SVG path data token by token."""

    def __init__(self, data):
        self.data = data
        self.pos = 0

    def skip_separators(self):
        while self.pos < len(self.data) and self.data[self.pos] in SEPARATORS:
            self.pos += 1

    def at_end(self):
        self.skip_separators()
        return self.pos >= len(self.data)

    def take_command(self):
        """The next command letter, or None when the next token is an implicit repeat's number."""
        self.skip_separators()
        if not self.data[self.pos].isalpha():
            return None
        self.pos += 1
        return self.data[self.pos - 1]

    def take_flag(self):
        self.skip_separators()
        self.pos += 1
        return float(self.data[self.pos - 1])

    def take_number(self):
        self.skip_separators()
        match = NUMBER.match(self.data, self.pos)
        if match is None:
            raise ValueError(f"expected a number at {self.pos}: {self.data[self.pos:self.pos + 20]!r}")
        self.pos = match.end()
        return float(match.group())


def is_arc_flag(command, index):
    return command.lower() == "a" and index in ARC_FLAG_INDEXES


def take_args(cursor, command):
    """One segment's arguments; an arc's two flags are single characters, packed or not."""
    return [
        cursor.take_flag() if is_arc_flag(command, index) else cursor.take_number()
        for index in range(ARG_COUNTS[command.lower()])
    ]


def repeat_of(command):
    """The command an implicit repeat runs: a move's extra pairs are lines."""
    return {"m": "l", "M": "L"}.get(command, command)


def parse(data):
    """[(command, args)] with one entry per segment, implicit repeats made explicit."""
    cursor = PathCursor(data)
    segments = []
    command = None
    while not cursor.at_end():
        command = cursor.take_command() or repeat_of(command)
        segments.append((command, take_args(cursor, command)))
    return segments


def format_number(value):
    text = f"{value:.4f}".rstrip("0").rstrip(".")
    return "0" if text in ("-0", "") else text


def format_segment(command, args):
    parts = [str(int(arg)) if is_arc_flag(command, index) else format_number(arg) for index, arg in enumerate(args)]
    return command + " ".join(parts)


def normalize(data):
    return "".join(format_segment(command, args) for command, args in parse(data))


@dataclass
class Icon:
    """One logo to generate: its Kotlin val, display name, icon set and SVG file name."""

    val: str
    title: str
    kind: str
    svg_name: str


@dataclass
class SvgPath:
    data: str
    alpha: str | None
    even_odd: bool


def read_paths(svg):
    """The SVG's paths: normalized data, opacity as written (None when opaque), and fill rule."""
    view_box = re.search(r'viewBox="([^"]+)"', svg).group(1)
    if view_box != "0 0 24 24":
        raise ValueError(f"unexpected viewBox {view_box}")
    root_even_odd = re.search(r'<svg[^>]*fill-rule="evenodd"', svg) is not None
    paths = []
    for match in re.finditer(r"<path([^>]*)>", svg):
        attrs = match.group(1)
        opacity = re.search(r'(?:fill-)?opacity="([^"]+)"', attrs)
        rule = re.search(r'fill-rule="([^"]+)"', attrs)
        even_odd = rule.group(1) == "evenodd" if rule else root_even_odd
        alpha = opacity.group(1) if opacity and opacity.group(1) not in ("1", "1.0") else None
        paths.append(SvgPath(normalize(re.search(r'\sd="([^"]+)"', attrs).group(1)), alpha, even_odd))
    if len({path.even_odd for path in paths}) != 1:
        raise ValueError("mixed fill rules")
    return paths


def kotlin_path(path):
    lines = [path.data[i:i + LINE_WIDTH] for i in range(0, len(path.data), LINE_WIDTH)]
    literal = " +\n".join(f'            "{line}"' for line in lines)
    alpha = f"\n            alpha = {float(path.alpha):g}f," if path.alpha else ""
    return f"        BrandPath(\n{literal},{alpha}\n        ),"


def kotlin_file(icon, paths):
    even_odd = paths[0].even_odd
    imports = "" if even_odd else "import androidx.compose.ui.graphics.PathFillType\n\n"
    fill = "" if even_odd else "\n    fillType = PathFillType.NonZero,"
    body = "\n".join(kotlin_path(path) for path in paths)
    return f'''package com.letta.mobile.ui.providers.icons

{imports}// From {SOURCES[icon.kind]} icons/{icon.svg_name}.svg.
// Generated by scripts/brand/provider_icons.py, which writes one explicit command per segment.
// The {icon.title} logo is a trademark of its owner, used nominatively to identify the provider.
internal val {icon.val}Logo = BrandLogo(
    name = "{icon.title}",{fill}
    paths = listOf(
{body}
    ),
)
'''


def contained(base, name):
    """base/name, refused unless it stays inside base (names come from ICONS, never from input)."""
    target = (base / name).resolve()
    if not target.is_relative_to(base):
        raise ValueError(f"{name} leaves {base}")
    return target


def main(argv):
    lobe, simple, out = (Path(arg).resolve(strict=True) for arg in argv[1:4])
    sets = {"lobe": lobe, "simple": simple}
    for icon in (Icon(*entry) for entry in ICONS):
        svg = contained(sets[icon.kind], f"{icon.svg_name}.svg").read_text(encoding="utf-8")
        paths = read_paths(svg)
        contained(out, f"{icon.val}Logo.kt").write_text(kotlin_file(icon, paths), encoding="utf-8", newline="\n")
        print(f"{icon.val}\t{icon.kind}\t{icon.svg_name}\t{len(paths)}\t{'evenodd' if paths[0].even_odd else 'nonzero'}")


if __name__ == "__main__":
    main(sys.argv)
