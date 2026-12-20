#!/usr/bin/env python3
"""Minimal Maven POM resolver: downloads AAR/JAR deps via curl (Java network
is blocked in this VM) into ~/workspace/tools/maven-deps/."""
import os, re, subprocess, sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPOS = ["https://dl.google.com/android/repository/addons2-1.xml",  # placeholder
         "https://maven.google.com/", "https://repo.maven.apache.org/maven2/"]
REPOS = REPOS[1:]
OUT = Path.home() / "workspace/tools/maven-deps"
OUT.mkdir(parents=True, exist_ok=True)
NS = {"m": "http://maven.apache.org/POM/4.0.0"}

def fetch(url, dest):
    if dest.exists() and dest.stat().st_size > 0:
        return True
    r = subprocess.run(["curl", "-sfL", "--max-time", "60", "-o", str(dest), url])
    return r.returncode == 0 and dest.exists() and dest.stat().st_size > 0

def path_of(g, a, v, ext):
    return f"{g.replace('.', '/')}/{a}/{v}/{a}-{v}.{ext}"

def download(g, a, v, ext):
    dest = OUT / f"{g}__{a}__{v}.{ext}"
    for repo in REPOS:
        if fetch(repo + path_of(g, a, v, ext), dest):
            return dest
    return None

def text(el, tag):
    c = el.find(f"m:{tag}", NS)
    return c.text.strip() if c is not None and c.text else None

def resolve_props(s, props):
    if s is None:
        return None
    for _ in range(5):
        m = re.search(r"\$\{([^}]+)\}", s)
        if not m:
            break
        s = s.replace(m.group(0), props.get(m.group(1), m.group(0)))
    return s

pom_cache = {}
def load_pom(g, a, v):
    key = (g, a, v)
    if key in pom_cache:
        return pom_cache[key]
    f = download(g, a, v, "pom")
    if not f:
        pom_cache[key] = None
        return None
    try:
        root = ET.parse(f).getroot()
    except ET.ParseError:
        pom_cache[key] = None
        return None
    props = {}
    pel = root.find("m:properties", NS)
    if pel is not None:
        for c in pel:
            props[c.tag.split('}')[-1]] = (c.text or "").strip()
    props["project.groupId"] = text(root, "groupId") or g
    props["project.artifactId"] = text(root, "artifactId") or a
    props["project.version"] = text(root, "version") or v
    props["pom.groupId"] = props["project.groupId"]
    props["pom.version"] = props["project.version"]
    parent = root.find("m:parent", NS)
    managed = {}
    if parent is not None:
        pg, pa, pv = text(parent, "groupId"), text(parent, "artifactId"), text(parent, "version")
        pdata = load_pom(pg, pa, pv)
        if pdata:
            props = {**pdata["props"], **props}
            managed = dict(pdata["managed"])
    dm = root.find("m:dependencyManagement/m:dependencies", NS)
    if dm is not None:
        for d in dm.findall("m:dependency", NS):
            dg, da = text(d, "groupId"), text(d, "artifactId")
            dv = resolve_props(text(d, "version"), props)
            scope = text(d, "scope")
            typ = text(d, "type") or "jar"
            if scope == "import" and typ == "pom" and dv:
                bom = load_pom(dg, da, dv)
                if bom:
                    managed.update(bom["managed"])
            elif dg and da and dv:
                managed[(dg, da)] = dv
    deps = []
    del_ = root.find("m:dependencies", NS)
    if del_ is not None:
        for d in del_.findall("m:dependency", NS):
            dg = resolve_props(text(d, "groupId"), props)
            da = resolve_props(text(d, "artifactId"), props)
            dv = resolve_props(text(d, "version"), props) or managed.get((dg, da))
            if dv:
                dv = dv.strip().strip("[]()").split(",")[0].strip()
            scope = text(d, "scope") or "compile"
            typ = text(d, "type") or "jar"
            optional = text(d, "optional") == "true"
            if dg and da and dv and scope in ("compile", "runtime") and not optional:
                deps.append((dg, da, dv, typ))
    packaging = text(root, "packaging") or "jar"
    data = {"props": props, "managed": managed, "deps": deps, "packaging": packaging}
    pom_cache[key] = data
    return data

def ver_key(v):
    parts = re.split(r"[.\-]", v)
    out = []
    for p in parts:
        out.append((0, int(p)) if p.isdigit() else (1, p))
    return out

ROOTS = [
    ("androidx.core", "core-ktx", "1.13.1"),
    ("androidx.lifecycle", "lifecycle-runtime-ktx", "2.8.4"),
    ("androidx.activity", "activity-compose", "1.9.1"),
    ("androidx.compose.ui", "ui", "1.6.8"),
    ("androidx.compose.ui", "ui-graphics", "1.6.8"),
    ("androidx.compose.ui", "ui-tooling-preview", "1.6.8"),
    ("androidx.compose.material3", "material3", "1.2.1"),
    ("com.jakewharton.timber", "timber", "5.0.1"),
    ("androidx.compose.material", "material-icons-extended", "1.6.8"),
    ("androidx.navigation", "navigation-compose", "2.7.7"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "1.9.24"),
    ("org.jetbrains.kotlinx", "kotlinx-coroutines-android", "1.7.3"),
]

selected = {}
queue = list(ROOTS)
seen = set()
while queue:
    g, a, v = queue.pop(0)
    cur = selected.get((g, a))
    if cur and ver_key(cur) >= ver_key(v):
        continue
    selected[(g, a)] = v
    data = load_pom(g, a, v)
    if not data:
        print("POM MISSING", g, a, v)
        continue
    for dg, da, dv, typ in data["deps"]:
        if typ in ("jar", "aar", "bundle"):
            queue.append((dg, da, dv))

print(f"selected {len(selected)} artifacts")
failed = []
for (g, a), v in sorted(selected.items()):
    data = load_pom(g, a, v)
    packaging = data["packaging"] if data else "jar"
    exts = ["aar", "jar"] if packaging in ("aar", "bundle") else ["jar", "aar"]
    got = None
    for ext in exts:
        got = download(g, a, v, ext)
        if got:
            break
    if not got:
        failed.append((g, a, v))
        print("FAILED", g, a, v)
print("failed:", failed)
with open(OUT / "resolved.txt", "w") as fh:
    for (g, a), v in sorted(selected.items()):
        fh.write(f"{g}:{a}:{v}\n")
