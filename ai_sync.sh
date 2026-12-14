#!/usr/bin/env bash
set -euo pipefail

TASK="${1:-Проверь весь проект DirectCast на ошибки, допиши недостающие компоненты и выдай единую bash-команду обновления файлов с git commit и git push.}"
MODEL="${GEMINI_MODEL:-gemini-2.5-pro}"

if [ -z "${GEMINI_API_KEY:-}" ]; then
  echo "Ошибка: не задан GEMINI_API_KEY. Выполните: export GEMINI_API_KEY='ваш_ключ_из_ai_studio'"
  exit 1
fi

{
  echo "# DIRECTCAST PROJECT SNAPSHOT"
  find . -maxdepth 5 \
    -not -path '*/.git*' \
    -not -path '*/build*' \
    -not -path '*/.gradle*' \
    -not -path '*/.idea*' \
    -not -name 'directcast_full_export.txt' \
    -not -name '.ai_last_response.md' \
    -not -name 'ai_sync.sh' \
    -not -name '*.jks' \
    -not -name '*.keystore' \
    -not -name 'keystore.properties' | sort
  echo ""
  find . -type f \
    -not -path '*/.git*' \
    -not -path '*/build*' \
    -not -path '*/.gradle*' \
    -not -path '*/.idea*' \
    -not -name 'directcast_full_export.txt' \
    -not -name '.ai_last_response.md' \
    -not -name 'ai_sync.sh' \
    -not -name '*.jks' \
    -not -name '*.keystore' \
    -not -name 'keystore.properties' \
    -not -name 'gradlew' \
    -not -name 'gradlew.bat' \
    -not -name '*.jar' \
    -not -name '*.png' \
    -not -name '*.webp' | sort | while IFS= read -r file; do
      echo "=== FILE: $file ==="
      cat "$file"
      echo ""
    done
} > directcast_full_export.txt

python3 - <<'PY' "$TASK" > .ai_payload.json
import json, sys

task = sys.argv[1]
with open("directcast_full_export.txt", "r", encoding="utf-8", errors="replace") as f:
    project_dump = f.read()

system_instruction = (
    "Ты — автономный Android-разработчик проекта DirectCast (Kotlin 2.0.21, Target SDK 34, Min SDK 29). "
    "Отвечай кратко и строго по делу. "
    "Правила: 1) видеопоток только по TCP (UDP запрещён для медиа); "
    "2) UDP только для автопоиска (broadcast + порт 5000) и нормализация IP (запятые/пробелы -> точки); "
    "3) H.264 Baseline Profile с fallback при -1010 (0xfffffc0e); "
    "4) захват экрана только через Foreground Service; "
    "5) сохраняй applicationId com.directcast и подпись APK. "
    "Выдавай готовый код целиком и единую bash-команду для Termux (cat <<'EOF', git add -A, git commit, git pull --rebase origin main, git push)."
)

payload = {
    "system_instruction": {"parts": [{"text": system_instruction}]},
    "contents": [{
        "role": "user",
        "parts": [
            {"text": f"Задача:\n{task}\n\nПолный код проекта:\n{project_dump}"}
        ]
    }],
    "generationConfig": {"temperature": 0.15}
}
print(json.dumps(payload, ensure_ascii=False))
PY

curl -sS -X POST \
  "https://generativelanguage.googleapis.com/v1beta/models/${MODEL}:generateContent?key=${GEMINI_API_KEY}" \
  -H "Content-Type: application/json" \
  -d @.ai_payload.json > .ai_raw_response.json

rm -f .ai_payload.json

python3 - <<'PY'
import json
with open(".ai_raw_response.json", "r", encoding="utf-8", errors="replace") as f:
    data = json.load(f)

if "error" in data:
    print("API ERROR:", json.dumps(data["error"], ensure_ascii=False, indent=2))
    raise SystemExit(1)

parts = data.get("candidates", [{}])[0].get("content", {}).get("parts", [])
text = "\n".join(p.get("text", "") for p in parts if "text" in p)
with open(".ai_last_response.md", "w", encoding="utf-8") as out:
    out.write(text)
print(text)
PY
rm -f .ai_raw_response.json
