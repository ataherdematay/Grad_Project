#!/usr/bin/env bash
# BiTadilat: entegrasyon testlerini canlı gösterim betiği.
#   Adım 1/2: gerçek Craftgate sandbox testleri (profil craftgate-it, 10 test)
#   Adım 2/2: WireMock + PostgreSQL senaryo testleri (profil it-demo, 22 test)
# Seçenekler: --only sandbox|scenarios   --no-pause   --no-open   --help
# Anahtar değerleri hiçbir yere yazdırılmaz.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BACKEND="$ROOT/backend"
DOC="$ROOT/docs/deliverables/INTEGRATION_TESTS.md"
GUIDE="$ROOT/docs/demo/INTEGRATION_TEST_DEMO.md"

ONLY="all"; PAUSE=1; OPEN=1
while [ $# -gt 0 ]; do
  case "$1" in
    --only) [ $# -ge 2 ] || { echo "--only bir değer ister: sandbox veya scenarios" >&2; exit 2; }; ONLY="$2"; shift 2 ;;
    --only=*) ONLY="${1#--only=}"; shift ;;
    --no-pause) PAUSE=0; shift ;;
    --no-open) OPEN=0; shift ;;
    -h|--help) sed -n '2,6p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Bilinmeyen seçenek: $1 (bkz. --help)" >&2; exit 2 ;;
  esac
done
case "$ONLY" in all|sandbox|scenarios) ;; *) echo "--only değeri sandbox veya scenarios olmalı." >&2; exit 2 ;; esac
[ -t 0 ] || PAUSE=0

if [ -t 1 ]; then B=$'\033[1m'; G=$'\033[32m'; R=$'\033[31m'; Y=$'\033[33m'; C=$'\033[36m'; N=$'\033[0m'; else B=; G=; R=; Y=; C=; N=; fi
say()  { printf '%s\n' "$*"; }
head1(){ printf '\n%s== %s ==%s\n' "$B$C" "$*" "$N"; }
ok()   { printf '  %s✔%s %s\n' "$G" "$N" "$*"; }
bad()  { printf '  %s✘%s %s\n' "$R" "$N" "$*"; }
warn() { printf '  %s!%s %s\n' "$Y" "$N" "$*"; }
die()  { bad "$*"; exit 1; }

WANT_SANDBOX=0; WANT_SCEN=0
[ "$ONLY" != scenarios ] && WANT_SANDBOX=1
[ "$ONLY" != sandbox ] && WANT_SCEN=1

# ---------------------------------------------------------------- Ön kontroller
head1 "Ön kontroller"
command -v java >/dev/null 2>&1 || die "Java bulunamadı. JDK 21 kurun (brew install openjdk@21)."
JV="$(java -version 2>&1 | head -1)"
JMAJ="$(sed -nE 's/.*version "([0-9]+).*/\1/p' <<<"$JV")"
if [ "${JMAJ:-0}" -ge 21 ] 2>/dev/null; then ok "Java: $JV"; else die "Java 21 gerekir, bulunan: $JV (brew install openjdk@21)"; fi
[ -x "$BACKEND/mvnw" ] || die "backend/mvnw bulunamadı: $BACKEND"
ok "Maven: backend/mvnw (Maven Wrapper)"

command -v pg_isready >/dev/null 2>&1 || die "pg_isready bulunamadı. PostgreSQL kurun (brew install postgresql@16)."
PGHOST_="${PGHOST:-localhost}"; PGPORT_="${PGPORT:-5432}"
if pg_isready -q -h "$PGHOST_" -p "$PGPORT_"; then
  ok "PostgreSQL erişilebilir ($PGHOST_:$PGPORT_)"
else
  die "PostgreSQL'e ulaşılamıyor ($PGHOST_:$PGPORT_). Yerel sunucuysa başlatın: brew services start postgresql@16; PGHOST/PGPORT tanımlıysa doğru olduğunu kontrol edin."
fi
command -v createdb >/dev/null 2>&1 && command -v dropdb >/dev/null 2>&1 || die "createdb/dropdb bulunamadı (PostgreSQL istemci araçları)."

if [ "$WANT_SANDBOX" = 1 ]; then
  if [ -z "${CRAFTGATE_API_KEY:-}" ] || [ -z "${CRAFTGATE_SECRET_KEY:-}" ]; then
    bad "CRAFTGATE_API_KEY / CRAFTGATE_SECRET_KEY tanımlı değil; gerçek sandbox adımı çalıştırılamaz."
    bad "Anahtarları ortama verin (değerleri yazmayın, kabuk profilinizden alın) ya da --only scenarios kullanın."
    exit 1
  fi
  ok "CRAFTGATE_API_KEY tanımlı"
  ok "CRAFTGATE_SECRET_KEY tanımlı"
  case "$CRAFTGATE_API_KEY" in
    sandbox-demo*) die "Anahtar 'sandbox-demo' sahte kipi; gerçek sandbox anahtarı gerekir." ;;
  esac
  ok "Anahtar sahte 'sandbox-demo' kipi değil"
  BASE="${CRAFTGATE_BASE_URL:-https://sandbox-api.craftgate.io}"
  case "$BASE" in
    https://sandbox-api.craftgate.io*) ok "Craftgate adresi sandbox: $BASE (gerçek para yok)" ;;
    *) die "CRAFTGATE_BASE_URL sandbox değil: $BASE" ;;
  esac
else
  warn "Yalnızca senaryo paketi seçildi: Craftgate anahtarı gerekmez, gerçek ağa çıkılmaz."
fi

# ---------------------------------------------------------------- Test veritabanı
DBNAME="bitadilat_demo_$$_$(date +%s)"
LOG_DIR="$(mktemp -d "${TMPDIR:-/tmp}/bitadilat-demo.XXXXXX")"
cleanup() {
  # --force: Ctrl+C sonrası kapanmakta olan test JVM'inin bağlantısı silmeyi engellemesin (PostgreSQL 13+)
  dropdb --if-exists --force -h "$PGHOST_" -p "$PGPORT_" "$DBNAME" >/dev/null 2>&1 \
    || dropdb --if-exists -h "$PGHOST_" -p "$PGPORT_" "$DBNAME" >/dev/null 2>&1 || true
  rm -rf "$LOG_DIR"
}
trap cleanup EXIT
trap 'echo; warn "Kesildi; geçici veritabanı siliniyor."; exit 130' INT TERM
createdb -h "$PGHOST_" -p "$PGPORT_" "$DBNAME" || die "Geçici veritabanı oluşturulamadı."
ok "Geçici test veritabanı hazır: $DBNAME (sonunda silinir)"
export TEST_DB_URL="jdbc:postgresql://$PGHOST_:$PGPORT_/$DBNAME"
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  warn "Docker açık: testler Testcontainers PostgreSQL'ini kullanabilir (sorun değil, yalnızca bilgi)."
fi

cd "$BACKEND"
rm -rf target/surefire-reports target/reports target/site
MVN=(./mvnw -B -ntp)

head1 "Derleme (bir kez)"
t0=$SECONDS
if ! "${MVN[@]}" -q -Pit-demo test-compile >"$LOG_DIR/compile.log" 2>&1; then
  tail -40 "$LOG_DIR/compile.log"; die "Derleme başarısız."
fi
ok "Test sınıfları derlendi ($((SECONDS - t0)) sn)"

# run_step <başlık> <profil> <maven ek argümanları...>  ->  RES_TOTAL RES_FAIL RES_SKIP RES_SECS RES_RC
RES_TOTAL=0; RES_FAIL=0; RES_SKIP=0; RES_SECS=0; RES_RC=0
run_step() {
  local profile="$1"; shift
  local log="$LOG_DIR/$profile.log" t=$SECONDS
  set +e
  # Ağaç çıktısını (T E S T S ... Results) canlı göster; tam günlük dosyaya da yazılır
  "${MVN[@]}" -P"$profile" test "$@" 2>&1 | tee "$log" | awk '/T E S T S/{on=1; next} /Results:/{on=0} on&&!/OpenJDK 64-Bit/&&!/^\[INFO\] *$/&&!/^\[INFO\] -----/{sub(/^\[INFO\] /,""); print "  " $0; fflush()}'
  RES_RC=${PIPESTATUS[0]}
  set -e
  RES_SECS=$((SECONDS - t))
  local line
  line="$(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: [0-9]+, Failures' "$log" | tail -1 || true)"
  RES_TOTAL="$(sed -nE 's/.*Tests run: ([0-9]+),.*/\1/p' <<<"$line")"; RES_TOTAL="${RES_TOTAL:-0}"
  local f e
  f="$(sed -nE 's/.*Failures: ([0-9]+),.*/\1/p' <<<"$line")"; e="$(sed -nE 's/.*Errors: ([0-9]+),.*/\1/p' <<<"$line")"
  RES_FAIL=$(( ${f:-0} + ${e:-0} ))
  RES_SKIP="$(sed -nE 's/.*Skipped: ([0-9]+).*/\1/p' <<<"$line")"; RES_SKIP="${RES_SKIP:-0}"
}
summary() {
  local name="$1" passed=$((RES_TOTAL - RES_FAIL - RES_SKIP))
  echo
  if [ "$RES_RC" = 0 ] && [ "$RES_FAIL" = 0 ] && [ "$RES_TOTAL" -gt 0 ]; then
    ok "$name: $passed geçti, $RES_FAIL kaldı, $RES_SKIP atlandı (toplam $RES_TOTAL), süre ${RES_SECS} sn"
    return 0
  fi
  bad "$name: $passed geçti, $RES_FAIL kaldı, $RES_SKIP atlandı (toplam $RES_TOTAL), süre ${RES_SECS} sn"
  # Yalnızca Surefire'ın başarısız test listesi; Maven'ın "Help 1" kalıp satırları gösterilmez
  awk '/Results:/{on=1; next} on&&/Tests run:/{exit} on&&/^\[ERROR\] ./{sub(/^\[ERROR\] /,"    "); print}' "$LOG_DIR/$2.log" | head -25 || true
  if [ "$RES_TOTAL" = 0 ]; then tail -15 "$LOG_DIR/$2.log" | sed 's/^/    /'; fi
  return 1
}
pause() {
  [ "$PAUSE" = 1 ] || return 0
  printf '\n%sEnter tuşuna basın, devam edelim...%s' "$B" "$N"; read -r _ || true
}

FAILED=0
START=$SECONDS

if [ "$WANT_SANDBOX" = 1 ]; then
  head1 "Adım 1/2: Gerçek Craftgate sandbox testleri"
  say "  Gerçek istemci, gerçek ağ: sandbox-api.craftgate.io (3DS, iade, kart reddi, callback imzası)"
  say ""
  run_step craftgate-it -Dgroups=craftgate-sandbox
  summary "Gerçek sandbox" craftgate-it || FAILED=1
  # Panelde bulmak için Craftgate ödeme numaraları (çıktı dosyasından; anahtar içermez)
  PAYS="$(grep -hoE '3DS başlatıldı\. paymentId=[0-9]+ externalId=it-[^ ]*' target/surefire-reports/*Sandbox*-output.txt 2>/dev/null \
      | sed -E 's/3DS başlatıldı\. paymentId=([0-9]+) externalId=(.*)/    \1   \2/' | head -20 || true)"
  say ""
  if [ -n "$PAYS" ]; then
    say "  Sandbox panelinde bu koşunun ödemeleri (Ödeme Numarası   externalId 'it-it-<uuid>'; conversationId 'it-<uuid>'):"
    say "$PAYS"
  else
    warn "Bu koşuda Craftgate'te ödeme oluşmadı; panelde gösterilecek yeni kayıt yok."
  fi
  [ "$WANT_SCEN" = 1 ] && pause
fi

if [ "$WANT_SCEN" = 1 ]; then
  head1 "Adım 2/2: Senaryo bazlı entegrasyon testleri (WireMock + PostgreSQL)"
  say "  Backend + PostgreSQL gerçek; Craftgate yerine HTTP düzeyinde WireMock (SDK'nın gönderdiği istek gövdeleri doğrulanır)"
  say ""
  run_step it-demo
  summary "Senaryo paketi" it-demo || FAILED=1
fi

# ---------------------------------------------------------------- HTML rapor
head1 "HTML test raporu"
REPORT=""
if "${MVN[@]}" -q -Pit-demo org.apache.maven.plugins:maven-surefire-report-plugin:3.5.6:report-only >"$LOG_DIR/report.log" 2>&1; then
  for f in target/reports/surefire.html target/site/surefire-report.html; do
    [ -f "$f" ] && { REPORT="$BACKEND/$f"; break; }
  done
fi
if [ -n "$REPORT" ]; then
  ok "Rapor: $REPORT"
  # Kalıcı kopya: temizlik trap'i yalnızca geçici günlükleri siler.
else
  warn "HTML rapor üretilemedi (günlük: $(tail -3 "$LOG_DIR/report.log" | tr '\n' ' '))"
fi
ok "Ham sonuçlar: $BACKEND/target/surefire-reports/"
ok "Belge (UC / alt sistem izlenebilirliği): $DOC"
[ -f "$GUIDE" ] && ok "Sunum rehberi: $GUIDE"
if [ -n "$REPORT" ] && [ "$OPEN" = 1 ]; then
  if command -v open >/dev/null 2>&1; then open "$REPORT" || true; fi
fi

head1 "Sonuç"
if [ "$FAILED" = 0 ]; then
  ok "Tüm adımlar geçti. Toplam süre: $((SECONDS - START)) sn"
else
  bad "Başarısız test var. Toplam süre: $((SECONDS - START)) sn"
fi
exit "$FAILED"
