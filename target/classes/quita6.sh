#!/usr/bin/env bash
set -euo pipefail

DIR="."
DRYRUN=0
RECURSE=0

usage() {
  echo "Uso: $0 [-n] [-r] [directorio]"
  echo "  -n  Simulación (no renombra)"
  echo "  -r  Recursivo (subcarpetas)"
}

while getopts ":nrh" opt; do
  case "$opt" in
    n) DRYRUN=1 ;;
    r) RECURSE=1 ;;
    h) usage; exit 0 ;;
    *) usage; exit 1 ;;
  esac
done
shift $((OPTIND - 1))
DIR="${1:-$DIR}"

# find: solo PDFs
if [[ "$RECURSE" -eq 1 ]]; then
  FIND_CMD=(find "$DIR" -type f \( -iname '*.pdf' \) -print0)
else
  FIND_CMD=(find "$DIR" -maxdepth 1 -type f \( -iname '*.pdf' \) -print0)
fi

"${FIND_CMD[@]}" | while IFS= read -r -d '' path; do
  dir=$(dirname -- "$path")
  file=$(basename -- "$path")

  base="${file%.*}"
  ext=".${file##*.}"

  # Si el nombre (sin extensión) tiene menos de 6 chars, no tocar
  if (( ${#base} < 6 )); then
    echo "OMITIDO (nombre < 6): $path"
    continue
  fi

  newbase="${base:6}"
  if [[ -z "$newbase" ]]; then
    echo "OMITIDO (vacío tras cortar): $path"
    continue
  fi

  newfile="${newbase}${ext}"
  [[ "$newfile" == "$file" ]] && continue

  target="$dir/$newfile"

  # Evitar colisiones: añade _1, _2...
  if [[ -e "$target" ]]; then
    i=1
    while [[ -e "$dir/${newbase}_$i${ext}" ]]; do
      i=$((i+1))
    done
    newfile="${newbase}_$i${ext}"
    target="$dir/$newfile"
  fi

  echo "Renombrar: $path -> $target"
  if [[ "$DRYRUN" -eq 0 ]]; then
    mv -n -- "$path" "$target"
  fi
done
