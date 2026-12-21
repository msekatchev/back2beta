#!/usr/bin/env bash
# Builds a ready-to-import Prism Launcher instance: out/Back2Beta-1.7.9-Turbo.zip
#
# Usage: ./build.sh <Back2Beta 1.7.9 download>
#   The argument is SamMaddie's Back2Beta 1.7.9 download (the MultiMC instance .zip or the mod files .zip from the
#   forum thread) or the Back2Beta jar mod (.jar) taken from an existing instance's jarmods/ folder.
#
# Needs: a JDK 11+ (javac/jar/java on PATH or JAVA_HOME), curl, unzip, zip. Works on macOS and Linux.
# Everything else (vanilla b1.7.3 client, ASM, LWJGL 3 compile jars, legacy-lwjgl3) is downloaded from official
# sources and verified by SHA-1. Nothing from Mojang or Back2Beta is redistributed by this repository.
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$PWD"
IN="${1:-}"
[ -n "$IN" ] && [ -f "$IN" ] || { sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }
IN="$(cd "$(dirname "$IN")" && pwd)/$(basename "$IN")"

BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"
JAVAC="${BIN}javac"; JAR="${BIN}jar"; JAVA="${BIN}java"
command -v "$JAVAC" >/dev/null || { echo "javac not found: install a JDK 11+ (e.g. Temurin 21) or set JAVA_HOME" >&2; exit 1; }
JV=$("$JAVAC" -version 2>&1 | sed -E 's/^javac ([0-9]+).*/\1/')
[ "${JV:-0}" -ge 11 ] 2>/dev/null || { echo "JDK 11+ required (found javac $JV)" >&2; exit 1; }
sha1() { if command -v sha1sum >/dev/null; then sha1sum "$1" | cut -c1-40; else shasum "$1" | cut -c1-40; fi; }

B=build; D=$B/deps
rm -rf "$B/work" && mkdir -p "$D" "$B/work" out

fetch() { # url sha1 file
  local f="$D/$3"
  if [ -f "$f" ] && [ "$(sha1 "$f")" = "$2" ]; then return; fi
  echo "[build] downloading $3"
  curl -fsSL "$1" -o "$f.part"
  [ "$(sha1 "$f.part")" = "$2" ] || { echo "SHA-1 mismatch for $1" >&2; rm -f "$f.part"; exit 1; }
  mv "$f.part" "$f"
}
MC=https://repo1.maven.org/maven2
fetch https://launcher.mojang.com/v1/objects/43db9b498cb67058d2e12d394e6507722e71bb45/client.jar 43db9b498cb67058d2e12d394e6507722e71bb45 minecraft-b1.7.3-client.jar
fetch https://maven.glass-launcher.net/releases/org/mcphackers/legacy-lwjgl3/1.1-lwjgl3.3.3/legacy-lwjgl3-1.1-lwjgl3.3.3.jar ff840306b6fc7e12e3097bf51c89bebdcddcc2e9 legacy-lwjgl3-1.1-lwjgl3.3.3.jar
fetch $MC/org/ow2/asm/asm/9.7.1/asm-9.7.1.jar f0ed132a49244b042cd0e15702ab9f2ce3cc8436 asm-9.7.1.jar
fetch $MC/org/ow2/asm/asm-tree/9.7.1/asm-tree-9.7.1.jar 3a53139787663b139de76b627fca0084ab60d32c asm-tree-9.7.1.jar
fetch $MC/org/ow2/asm/asm-analysis/9.7.1/asm-analysis-9.7.1.jar f97a3b319f0ed6a8cd944dc79060d3912a28985f asm-analysis-9.7.1.jar
fetch $MC/org/ow2/asm/asm-util/9.7.1/asm-util-9.7.1.jar 9e23359b598ec6b74b23e53110dd5c577adf2243 asm-util-9.7.1.jar
fetch $MC/org/ow2/asm/asm-commons/9.7.1/asm-commons-9.7.1.jar 406c6a2225cfe1819f102a161e54cc16a5c24f75 asm-commons-9.7.1.jar
fetch $MC/org/lwjgl/lwjgl/3.3.3/lwjgl-3.3.3.jar 29589b5f87ed335a6c7e7ee6a5775f81f97ecb84 lwjgl-3.3.3.jar
fetch $MC/org/lwjgl/lwjgl-glfw/3.3.3/lwjgl-glfw-3.3.3.jar efa1eb78c5ccd840e9f329717109b5e892d72f8e lwjgl-glfw-3.3.3.jar
fetch $MC/org/lwjgl/lwjgl-openal/3.3.3/lwjgl-openal-3.3.3.jar daada81ceb5fc0c291fbfdd4433cb8d9423577f2 lwjgl-openal-3.3.3.jar
fetch $MC/org/lwjgl/lwjgl-opengl/3.3.3/lwjgl-opengl-3.3.3.jar 02f6b0147078396a58979125a4c947664e98293a lwjgl-opengl-3.3.3.jar
fetch $MC/org/lwjgl/lwjgl-stb/3.3.3/lwjgl-stb-3.3.3.jar 25dd6161988d7e65f71d5065c99902402ee32746 lwjgl-stb-3.3.3.jar
fetch $MC/org/lwjgl/lwjgl-tinyfd/3.3.3/lwjgl-tinyfd-3.3.3.jar 82d755ca94b102e9ca77283b9e2dc46d1b15fbe5 lwjgl-tinyfd-3.3.3.jar
fetch $MC/org/lwjgl/lwjgl-jemalloc/3.3.3/lwjgl-jemalloc-3.3.3.jar b543467b7ff3c6920539a88ee602d34098628be5 lwjgl-jemalloc-3.3.3.jar
fetch $MC/net/java/jinput/jinput/2.0.5/jinput-2.0.5.jar 39c7796b469a600f72380316f6b1f11db6c2c7c4 jinput-2.0.5.jar
fetch $MC/net/java/jutils/jutils/1.0.0/jutils-1.0.0.jar e12fe1fda814bd348c1579329c86943d2cd3c6a6 jutils-1.0.0.jar

ASM_CP="$D/asm-9.7.1.jar:$D/asm-tree-9.7.1.jar:$D/asm-analysis-9.7.1.jar:$D/asm-util-9.7.1.jar:$D/asm-commons-9.7.1.jar"
LIB_CP="$D/legacy-lwjgl3-1.1-lwjgl3.3.3.jar"
for a in lwjgl lwjgl-glfw lwjgl-openal lwjgl-opengl lwjgl-stb lwjgl-tinyfd lwjgl-jemalloc; do LIB_CP="$LIB_CP:$D/$a-3.3.3.jar"; done
LIB_CP="$LIB_CP:$D/jinput-2.0.5.jar:$D/jutils-1.0.0.jar"

# --- Back2Beta jar mod from the user's own download
W="$B/work"; B2B="$W/back2beta.jar"
case "$IN" in
  *.jar) cp "$IN" "$B2B" ;;
  *.zip)
    J=$(unzip -Z1 "$IN" | grep -E '(^|/)jarmods/[^/]+\.jar$' | head -1 || true)
    [ -n "$J" ] || J=$(unzip -Z1 "$IN" | grep -E '\.jar$' | head -1 || true)
    if [ -n "$J" ]; then unzip -p "$IN" "$J" > "$B2B"
    elif unzip -Z1 "$IN" | grep -qE '^[^/]+\.class$'; then cp "$IN" "$B2B"   # loose class files: the zip is the jar mod
    else echo "Could not find the Back2Beta jar mod inside $IN" >&2; exit 1; fi ;;
  *) echo "Expected a .zip or .jar, got $IN" >&2; exit 1 ;;
esac
EXPECT=5240f0dbb56ff588f738ec7202738ebb4f25c551
[ "$(sha1 "$B2B")" = "$EXPECT" ] || echo "[build] WARNING: Back2Beta jar SHA-1 differs from the tested 1.7.9 jar; the patcher will refuse if anything it needs changed."

# --- vanilla + Back2Beta merged (input for the patcher; never shipped)
mkdir -p "$W/merged"
(cd "$W/merged" && unzip -qo "$ROOT/$D/minecraft-b1.7.3-client.jar" && rm -rf META-INF && unzip -qo "$ROOT/$B2B" && rm -rf META-INF && "$JAR" cf ../merged.jar .)

# --- patcher + performance features -> b2b-perf.jar (a jar mod layered after Back2Beta)
FEATURES="asyncgen chunkmap glx pace platform"
mkdir -p "$W/cls-patcher" "$W/cls-patches" "$W/cls-runtime" "$W/cls-launch"
"$JAVAC" -nowarn -cp "$ASM_CP" -d "$W/cls-patcher" $(find src/patcher -name '*.java')
PS=(); RS=()
for f in $FEATURES; do
  while IFS= read -r x; do PS+=("$x"); done < <(find "src/features/$f/patch" -name '*.java')
  while IFS= read -r x; do RS+=("$x"); done < <(find "src/features/$f/runtime" -name '*.java')
done
"$JAVAC" -nowarn -cp "$ASM_CP:$W/cls-patcher" -d "$W/cls-patches" "${PS[@]}"
"$JAVAC" -nowarn -Xlint:-options --release 8 -cp "$W/merged.jar:$LIB_CP" -d "$W/cls-runtime" "${RS[@]}"
"$JAVA" -cp "$ASM_CP:$W/cls-patcher:$W/cls-patches:$LIB_CP" b2bperf.patcher.Patcher "$W/merged.jar" "$W/cls-patches" "$W/b2b-perf.jar" "$W/cls-runtime" | grep -v '^\[Patcher\]   '

# --- GLFW launcher (main class for the instance)
"$JAVAC" -nowarn -Xlint:-options --release 8 -cp "$W/merged.jar:$LIB_CP" -d "$W/cls-launch" src/launcher/*.java
mkdir -p "$W/lib"; "$JAR" cf "$W/lib/b2b-glfw-launch-1.1.jar" -C "$W/cls-launch" .

# --- assemble the Prism instance
N="Back2Beta 1.7.9 Turbo"; I="$W/inst/$N"; UID_B2B=ae5fcd86-b2c0-4969-b26a-219b7550cfa0
mkdir -p "$I/patches" "$I/libraries" "$I/jarmods"
cp -R prism/instance/. "$I/"
cp prism/patches/*.json "$I/patches/"
cp "$W/lib/b2b-glfw-launch-1.1.jar" "$I/libraries/"
cp "$B2B" "$I/jarmods/$UID_B2B.jar"
cp "$W/b2b-perf.jar" "$I/jarmods/b2b-perf.jar"
cat > "$I/patches/org.multimc.jarmod.$UID_B2B.json" <<EOF
{
    "formatVersion": 1,
    "jarMods": [
        {
            "MMC-displayname": "Back2Beta 1.7.9",
            "MMC-filename": "$UID_B2B.jar",
            "MMC-hint": "local",
            "name": "org.multimc.jarmods:$UID_B2B:1"
        }
    ],
    "name": "Back2Beta 1.7.9 (jar mod)",
    "uid": "org.multimc.jarmod.$UID_B2B"
}
EOF
rm -f "out/Back2Beta-1.7.9-Turbo.zip"
(cd "$W/inst" && zip -qr -X "$ROOT/out/Back2Beta-1.7.9-Turbo.zip" "$N")
echo "[build] b2b-perf.jar sha1 $(sha1 "$W/b2b-perf.jar")"
echo "[build] done: out/Back2Beta-1.7.9-Turbo.zip  (Prism Launcher: Add Instance > Import > select this zip)"
