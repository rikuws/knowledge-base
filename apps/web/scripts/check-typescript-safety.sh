#!/bin/sh
set -eu

script_directory=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
web_directory=$(CDPATH= cd -- "$script_directory/.." && pwd)
failed=0

suppression_pattern='@ts-(ignore|nocheck|expect-error)([^[:alnum:]_-]|$)'
assertion_pattern='(^|[^[:alnum:]_.$])as[[:space:]]+any([^[:alnum:]_$]|$)'
annotation_pattern=':[[:space:]]*any([^[:alnum:]_$]|$)'
array_pattern='(^|[^[:alnum:]_.$])any[[:space:]]*\[[[:space:]]*\]'
generic_pattern='(<|,)[[:space:]]*any[[:space:]]*(,|>)'
standalone_pattern='(^|[^[:alnum:]_$])type[[:space:]]+[^=;]+=[[:space:]]*any([^[:alnum:]_$]|$)|(^|[^[:alnum:]_$])(extends|keyof|satisfies)[[:space:]]+any([^[:alnum:]_$]|$)|(^|[^[:alnum:]_.$])any[[:space:]]*(\||&)|(\||&)[[:space:]]*any([^[:alnum:]_$]|$)|\[[[:space:]]*any[[:space:]]*(,|\])|,[[:space:]]*any[[:space:]]*(,|\])'

assert_rejected() {
  sample=$1
  pattern=$2
  if ! printf '%s\n' "$sample" | grep -Eq "$pattern"; then
    printf '%s\n' "TypeScript safety guard failed its rejection self-test: $sample" >&2
    exit 2
  fi
}

assert_safe() {
  sample=$1
  for pattern in \
    "$suppression_pattern" \
    "$assertion_pattern" \
    "$annotation_pattern" \
    "$array_pattern" \
    "$generic_pattern" \
    "$standalone_pattern"
  do
    if printf '%s\n' "$sample" | grep -Eq "$pattern"; then
      printf '%s\n' "TypeScript safety guard failed its safe-syntax self-test: $sample" >&2
      exit 2
    fi
  done
}

assert_rejected '// @ts-ignore: unsafe escape hatch' "$suppression_pattern"
assert_rejected 'const value = input as any;' "$assertion_pattern"
assert_rejected 'let value: any;' "$annotation_pattern"
assert_rejected 'type Values = any[];' "$array_pattern"
assert_rejected 'type Value = Record<string, any>;' "$generic_pattern"
assert_rejected 'type Value = any;' "$standalone_pattern"
assert_rejected 'type Value<T> = T extends any ? string : never;' "$standalone_pattern"
assert_rejected 'type Value = keyof any;' "$standalone_pattern"
assert_rejected 'type Value = [any, string];' "$standalone_pattern"
assert_rejected 'type Value = any | string;' "$standalone_pattern"
assert_safe 'expect.any(AbortSignal)'
assert_safe 'const companyName = "Any Company";'
assert_safe '// Accept any available evidence from the API.'

check_pattern() {
  description=$1
  pattern=$2
  matches=$(
    find "$web_directory/src" "$web_directory/e2e" \
      -type d \( -name node_modules -o -name dist -o -name coverage \) -prune -o \
      -type f \( -name '*.ts' -o -name '*.tsx' \) \
      -exec grep -EnH "$pattern" {} + || true

    for file in "$web_directory"/*.ts "$web_directory"/*.tsx; do
      if [ -f "$file" ]; then
        grep -EnH "$pattern" "$file" || true
      fi
    done
  )

  if [ -n "$matches" ]; then
    printf '%s\n' "Disallowed $description:" "$matches" >&2
    failed=1
  fi
}

# Match TypeScript syntax, not uses such as `expect.any(...)` or words that
# merely contain "any". Keeping these checks separate makes failures actionable.
check_pattern \
  "TypeScript suppression directive" \
  "$suppression_pattern"
check_pattern \
  "any type assertion" \
  "$assertion_pattern"
check_pattern \
  "any type annotation" \
  "$annotation_pattern"
check_pattern \
  "any array type" \
  "$array_pattern"
check_pattern \
  "any generic type argument" \
  "$generic_pattern"
check_pattern \
  "standalone, conditional, union, or tuple any type" \
  "$standalone_pattern"

exit "$failed"
