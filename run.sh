#!/usr/bin/env bash
#
# 디버깅 문제집 실행기.
#
#   ./run.sh            모든 박스의 테스트를 돌린다
#   ./run.sh 01         01번 박스만 돌린다
#   ./run.sh 01 smoke   01번 박스의 환경 스모크만 돌린다 (Docker 확인용)
#   ./run.sh --check    solution/ 의 정답이 실제로 통과하는지 확인한다 (정답 노출 주의)
#
# JDK 는 gradle.properties 에서 21 로 고정되어 있으므로 JAVA_HOME 을 export 할 필요가 없다.

set -euo pipefail
cd "$(dirname "$0")"

GRADLE="./gradlew"
[ -x "$GRADLE" ] || GRADLE="gradle"

boxes() { ls -d [0-9][0-9]-* 2>/dev/null | sort; }

# --check: 각 박스의 solution 을 임시로 끼워 넣고 테스트가 통과하는지 확인한 뒤 원상 복구한다.
# 문제를 푸는 중이라면 쓰지 마세요. 정답 파일 이름이 화면에 보입니다.
if [ "${1:-}" = "--check" ]; then
    echo "!! solution 검증 모드입니다. 정답 파일명이 노출됩니다."
    read -r -p "계속하시겠습니까? [y/N] " ans
    [ "$ans" = "y" ] || exit 0

    for box in $(boxes); do
        [ -d "$box/solution" ] || continue
        echo "=== $box 정답 검증 ==="
        backup=$(mktemp -d)
        moved=()
        for f in "$box"/solution/*.kt; do
            [ -e "$f" ] || continue
            base=$(basename "$f")
            target=$(find "$box/src/main" -name "$base" | head -1)
            [ -n "$target" ] || continue
            cp "$target" "$backup/$base"
            cp "$f" "$target"
            moved+=("$base|$target")
        done

        set +e
        $GRADLE ":$box:test" --console=plain -q 2>&1 | grep -E '결과:|위반|BUILD'
        rc=$?
        set -e

        for entry in "${moved[@]}"; do
            cp "$backup/${entry%%|*}" "${entry##*|}"
        done
        rm -rf "$backup"
        echo "  (원본 복구 완료)"
    done
    exit 0
fi

# 인자 없음: 전체 실행
if [ $# -eq 0 ]; then
    for box in $(boxes); do
        echo
        echo "########## $box ##########"
        set +e
        # 박스마다 출력 형식이 달라서 키워드로 거르지 않는다.
        # 리포트 블록은 항상 "조건:" 으로 시작하므로 거기서부터 잘라낸다.
        $GRADLE ":$box:test" --console=plain 2>&1 | grep -A 16 ' 조건:' | grep -vE '^\s*$|^--$'
        set -e
    done
    exit 0
fi

# 박스 번호 지정
box=$(boxes | grep "^$1-" | head -1)
if [ -z "$box" ]; then
    echo "그런 박스가 없습니다: $1"
    echo "사용 가능:"; boxes | sed 's/^/  /'
    exit 1
fi

if [ "${2:-}" = "smoke" ]; then
    exec $GRADLE ":$box:test" --tests '*EnvironmentSmokeTest*' --console=plain
fi

exec $GRADLE ":$box:test" --console=plain
