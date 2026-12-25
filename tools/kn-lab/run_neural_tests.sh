#!/usr/bin/env bash
# Compila e testa SÓ o pacote neural do KN-004 (Kotlin puro: sem Android SDK, sem Gradle, sem CI).
# Serve para ter retorno em minutos no Termux, no Codespaces ou em qualquer Linux.
#
# Uso (Termux):
#   pkg install git curl openjdk-17 kotlin
#   git clone https://github.com/ar2233789-oss/kellvyn-ai-assistant && cd kellvyn-ai-assistant
#   git checkout <branch que você quer testar>
#   bash tools/kn-lab/run_neural_tests.sh
#
# Saída: no máximo 40 linhas de erro de compilação ou o resumo do JUnit. O log completo fica em $OUT/compile.log.
# Observação: se algum arquivo de neural/ importar android.*, o erro aparece aqui e diz qual.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$ROOT/android/app/src/main/java/com/kellvyn/assistant/neural"
TST="$ROOT/android/app/src/test/java/com/kellvyn/assistant/neural"
OUT="${TMPDIR:-/tmp}/kn-neural-build"
LIB="$OUT/lib"
mkdir -p "$LIB" "$OUT/classes"

for tool in kotlinc java curl; do
  command -v "$tool" >/dev/null 2>&1 || { echo "Falta '$tool'. No Termux: pkg install git curl openjdk-17 kotlin"; exit 2; }
done
[ -d "$SRC" ] || { echo "Pasta não encontrada: $SRC (esta branch não tem o núcleo neural)"; exit 2; }

export JAVA_OPTS="${JAVA_OPTS:--Xmx1536m}"

fetch() { [ -s "$LIB/$2" ] || curl -fsSL "$1" -o "$LIB/$2" || { echo "Falha ao baixar $2"; exit 2; }; }
fetch https://repo1.maven.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar junit.jar
fetch https://repo1.maven.org/maven2/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar hamcrest.jar
CP="$LIB/junit.jar:$LIB/hamcrest.jar"

NPROD=$(ls "$SRC"/*.kt 2>/dev/null | wc -l)
NTEST=$(ls "$TST"/*.kt 2>/dev/null | wc -l)
echo "== compilando $NPROD arquivos de produção e $NTEST de teste (pode levar alguns minutos) =="
rm -rf "$OUT/classes" && mkdir -p "$OUT/classes"
kotlinc -jvm-target 17 -cp "$CP" "$SRC"/*.kt "$TST"/*.kt -d "$OUT/classes" > "$OUT/compile.log" 2>&1
STATUS=$?
if grep -q "error:" "$OUT/compile.log" || [ $STATUS -ne 0 ]; then
  echo "== FALHOU A COMPILAÇÃO ($(grep -c 'error:' "$OUT/compile.log") erros) =="
  grep "error:" "$OUT/compile.log" | sed "s#$ROOT/##" | head -40
  echo "Log completo: $OUT/compile.log"
  exit 1
fi
echo "== compilou =="

KT_LIB="$(dirname "$(readlink -f "$(command -v kotlinc)")")/../lib"
STDLIB="$(ls "$KT_LIB"/kotlin-stdlib*.jar 2>/dev/null | tr '\n' ':')"
CLASSES=$(grep -hE "^(internal )?class [A-Za-z0-9_]+Test\b" "$TST"/*.kt | sed -E 's/^(internal )?class ([A-Za-z0-9_]+).*/com.kellvyn.assistant.neural.\2/' | tr '\n' ' ')
echo "== rodando $(echo "$CLASSES" | wc -w) classes de teste =="
java -cp "$OUT/classes:$CP:$STDLIB" org.junit.runner.JUnitCore $CLASSES > "$OUT/tests.log" 2>&1
TEST_STATUS=$?
grep -E "^(OK|FAILURES|Tests run)|^[0-9]+\) " "$OUT/tests.log" | head -40
echo "Log completo: $OUT/tests.log"
exit $TEST_STATUS
