#!/usr/bin/env bash
set -e
WORK="/mnt/c/Users/user/Downloads/커롬/s6lite"
PROJ="$WORK/HyunpleTV_Android"
OUT_DIR="$WORK/releases"
VER_FILE="$WORK/version.json"

# version.json에서 현재 버전을 읽어 다음 패치 버전 자동 계산 (인자 직접 입력 시 해당 버전 우선)
NEXT_VER=$(python3 -c "
import json, re, sys
from pathlib import Path

vf = Path('$VER_FILE')
gp = Path('$PROJ/app/build.gradle')

if vf.exists():
    cur = json.loads(vf.read_text()).get('version', '1.0.7')
else:
    m = re.search(r'versionName\s+\"([^\"]+)\"', gp.read_text())
    cur = m.group(1) if m else '1.0.7'

if len(sys.argv) > 1 and sys.argv[1].strip():
    nxt = sys.argv[1].strip().lstrip('v')
else:
    parts = [int(x) for x in cur.split('.')]
    parts[-1] += 1
    nxt = '.'.join(map(str, parts))

print(nxt)
" "$1")

CODE=$(( $(date +%s) / 100 ))
echo "=== 자동 계산된 다음 배포 버전: v$NEXT_VER (versionCode: $CODE) ==="

python3 -c "
import re
from pathlib import Path
gp = Path('$PROJ/app/build.gradle')
g = re.sub(r'versionName\s+\"[^\"]+\"', 'versionName \"$NEXT_VER\"', gp.read_text())
g = re.sub(r'versionCode\s+\d+', 'versionCode $CODE', g)
gp.write_text(g)
"

export ANDROID_HOME="$HOME/android-sdk"
cd "$PROJ" && ./gradlew assembleDebug

mkdir -p "$OUT_DIR"
APK="$OUT_DIR/Hyunple_system_${NEXT_VER//./_}.apk"
cp "$PROJ/app/build/outputs/apk/debug/app-debug.apk" "$APK"

gh release create "v$NEXT_VER" "$APK" --repo hypl-group/hyunple-tv-os --title "Hyunple TV OS v$NEXT_VER" --notes "Hyunple TV OS v$NEXT_VER 업데이트"

# 배포 성공 시 version.json에 최종 배포 버전 기록
python3 -c "
import json
from pathlib import Path
Path('$VER_FILE').write_text(json.dumps({'version': '$NEXT_VER'}, indent=2))
"
echo "=== v$NEXT_VER 배포 및 version.json 저장 완료! ==="
