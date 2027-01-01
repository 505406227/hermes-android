"""Build an offline worker from pinned browser distributions. No npm lifecycle or postinstall scripts."""
import argparse
import base64
import hashlib
import io
from pathlib import Path
import re
import tarfile
from urllib.request import urlopen

SOURCES = {
    "just-bash": ("3.6.5", "oR/6FaWAIj5ZjMK38NTwtxfJXeoYr/ItatVa6Wg8HZlZg9lYcGK/a9B8YzEmswIH82omEPvh7vz4vPvzUGNHPg==", "dist/bundle/browser.js"),
    "diff": ("8.0.4", "DPi0FmjiSU5EvQV0++GFDOJ9ASQUVFh5kD+OzOnYdi7n3Wpm9hWWGfB/O2blfHcMVTL5WkQXSnRiK9makhrcnw==", "dist/diff.min.js"),
    "sprintf-js": ("1.1.3", "Oo+0REFV59/rz3gfJNKQiBlwfHaSESl1pcGyABQsnnIfWOFt6JNj5gCog2U6MLZ//IGYD+nA8nI+mTShREReaA==", "src/sprintf.js"),
    "turndown": ("7.2.5", "EKZvCCFHh8sWttpAMs10U6niZFJ2cpz8LkCPlylxoG4JcHF50J7EHnnBW3AY1qXtUMu7kDjCp7dnggB1sIbqEQ==", "dist/turndown.js"),
}


def distribution(name, cache, offline):
    version, expected, script = SOURCES[name]
    filename = f"{name}-{version}.tgz"
    path = cache / filename
    if not path.is_file() and not offline:
        with urlopen(f"https://registry.npmjs.org/{name}/-/{filename}", timeout=90) as res:
            data = res.read(16 << 20)
    else:
        data = path.read_bytes()
    if hashlib.sha512(data).digest() != base64.b64decode(expected):
        raise ValueError(f"Wrong SHA-512 for {filename}")
    if not path.is_file():
        path.write_bytes(data)
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tar:
        def entry(key):
            file = tar.getmember("package/" + key)
            if not file.isfile() or file.size > 12 << 20:
                raise ValueError(key)
            return tar.extractfile(file).read().decode("utf8")
        return entry(script), f"{name} {version}\n\n{entry('LICENSE')}\n"


def build(cache, output, offline):
    output.mkdir(parents=True, exist_ok=True)
    cache.mkdir(parents=True, exist_ok=True)
    modules = {k: distribution(k, cache, offline) for k in SOURCES}
    public = modules["just-bash"][0]
    # Adapt only the browser entrypoint's five pinned external imports. Never import host node APIs.
    dependencies = {
        'import{sprintf as Po}from"sprintf-js"': 'const Po=__sprintf.sprintf',
        'import{gunzipSync as SN}from"node:zlib"': 'const SN=__noCompression',
        'import*as ew from"diff"': 'const ew=__diff',
        'import f$ from"turndown"': 'const f$=__turndown',
        'import{constants as ed,gunzipSync as P$,gzipSync as $$}from"node:zlib"':
            'const ed={},P$=__noCompression,$$=__noCompression',
    }
    for source, target in dependencies.items():
        if public.count(source) != 1:
            raise ValueError(source)
        public = public.replace(source, target)
    # The native read_file probe uses "sed ... | cut -b1-N". ByteString is Latin-1
    # over bytes, unlike cut -c's decoded UTF-8. Preserve the binary output flag.
    # The environment snapshot also uses Bash's alias -p. These are version-locked
    # adaptations of the virtual shell, never substitutions in commands from a user.
    for source, target in (
        ('if(Y(t))return X(hR);if(t.length===0)', 'if(Y(t))return X(hR);if(t.length===0||(t.length===1&&t[0]==="-p"))'),
        ('if(Y(t))return X(EO);let n=', 'if(Y(t))return X(EO);let byteMode=false;let n='),
        ('else if(m==="-c")s=t[++h];else if(m.startsWith("-c"))s=m.slice(2);',
         'else if(m==="-b"){byteMode=true;s=t[++h]}else if(m.startsWith("-b")){byteMode=true;s=m.slice(2)}'
         'else if(m==="-c")s=t[++h];else if(m.startsWith("-c"))s=m.slice(2);'),
        ('let c=(s?be(a.content):a.content).split(', 'let c=(s&&!byteMode?be(a.content):a.content).split('),
        ('return s?{stdout:f.build(),stderr:"",exitCode:0}:{stdout:f.build(),stderr:"",exitCode:0,stdoutKind:"bytes"',
         'return s&&!byteMode?{stdout:f.build(),stderr:"",exitCode:0}:{stdout:f.build(),stderr:"",exitCode:0,stdoutKind:"bytes"'),
    ):
        if public.count(source) != 1:
            raise ValueError(source)
        public = public.replace(source, target)
    # The native search_files tool asks for non-interactive ripgrep formatting.
    rg = 'name:"rg",async execute(t,e){let n=AC(t);return n.success?'
    if public.count(rg) != 1:
        raise ValueError("Unexpected rg entry point")
    public = public.replace(rg, 'name:"rg",async execute(t,e){return phoneSearch(t,async t=>{let n=AC(t);return n.success?')
    end = 'explicitLineNumbers:n.explicitLineNumbers}):n.error}},MN={name:"rg"'
    if public.count(end) != 1:
        raise ValueError("Unexpected rg exit")
    public = public.replace(end, 'explicitLineNumbers:n.explicitLineNumbers}):n.error})}},MN={name:"rg"')
    public, changed = re.subn(r'export\{Fm as Bash,Sr as InMemoryFs,[^}]+\};',
                             'return {Bash:Fm, InMemoryFs:Sr, defineCommand:E_};', public)
    if changed != 1:
        raise ValueError("Unexpected browser exports")
    # Keep UMD scope private. No eval, generated user programs or Android objects enter this worker.
    common = "(function(){const exports={};const module={exports};\n%s\nreturn exports;})();\n"
    worker = (
        "'use strict';\nconst __diff=" + common % modules["diff"][0]
        + "const __sprintf=" + common % modules["sprintf-js"][0]
        + "const __turndown=(()=>{\n" + modules["turndown"][0] + "\nreturn TurndownService;})();\n"
        + "const __noCompression=()=>{throw new Error('Compression unavailable')};\n"
        + "const {Bash,InMemoryFs,defineCommand}=(()=>{\n" + public + "\n})();\n"
        + Path(__file__).with_name("worker.js").read_text("utf8")
    )
    (output / "worker.js").write_text(worker, "utf8", newline="\n")
    notices = (
        "Hermes Android adapts the just-bash browser bundle for an offline worker.\n"
        "Changes: bundled imports, command compatibility and a restricted virtual filesystem.\n"
        "Source: https://github.com/vercel-labs/just-bash/tree/d24d395cb311cf79f074dbe87a8bacffc9b804f9\n\n"
        + "\n".join(pair[1] for pair in modules.values())
    )
    (output / "NOTICE.txt").write_text(notices, "utf8", newline="\n")


if __name__ == "__main__":
    import sys

    scripts_dir = Path(__file__).resolve().parents[2] / "scripts"
    if str(scripts_dir) not in sys.path:
        sys.path.insert(0, str(scripts_dir))
    from python_version_guard import ensure_pinned_python

    ensure_pinned_python(require_debug=False)
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    build(args.cache, args.output, args.offline)
