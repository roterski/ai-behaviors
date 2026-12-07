#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
HOOK="$REPO_DIR/hooks/inject-behaviors.sh"

TEST_HOME=$(mktemp -d)
export HOME="$TEST_HOME"
STDERR_FILE="$TEST_HOME/stderr"

PASS=0
FAIL=0

cleanup() { rm -rf "$TEST_HOME"; }
trap cleanup EXIT

# --- Helpers ---

invoke() {
  local prompt="${1:-}"
  local session_id="${2:-test-session}"
  local cwd="${3:-}"
  if [ -n "$cwd" ]; then
    jq -n --arg p "$prompt" --arg s "$session_id" --arg c "$cwd" \
      '{prompt: $p, session_id: $s, cwd: $c}' \
      | "$HOOK" 2>"$STDERR_FILE"
  else
    jq -n --arg p "$prompt" --arg s "$session_id" \
      '{prompt: $p, session_id: $s}' \
      | "$HOOK" 2>"$STDERR_FILE"
  fi
}

invoke_no_session() {
  local prompt="$1"
  jq -n --arg p "$prompt" '{prompt: $p}' \
    | "$HOOK" 2>"$STDERR_FILE"
}

context_of() { jq -r '.hookSpecificOutput.additionalContext // empty'; }

reset_state() { rm -rf "$TEST_HOME/.claude/behaviors-state"; }

run_test() {
  reset_state
  : > "$STDERR_FILE"
  printf "  %-55s " "$1"
}

pass() { PASS=$((PASS + 1)); echo "OK"; }

fail() {
  FAIL=$((FAIL + 1))
  echo "FAIL"
  echo "    $1" >&2
}

assert_empty() {
  if [ -n "$1" ]; then
    fail "expected empty output, got: ${1:0:80}"
  else
    pass
  fi
}

assert_contains() {
  if [[ "$1" == *"$2"* ]]; then
    return 0
  else
    fail "expected to contain: $2"
    return 1
  fi
}

assert_not_contains() {
  if [[ "$1" == *"$2"* ]]; then
    fail "expected NOT to contain: $2"
    return 1
  else
    return 0
  fi
}

assert_eq() {
  if [ "$1" = "$2" ]; then
    return 0
  else
    fail "expected '$2', got '$1'"
    return 1
  fi
}

# === Input gating ===

echo "Input gating:"

run_test "empty_prompt_produces_no_output"
OUT=$(invoke "")
assert_empty "$OUT"

run_test "no_hashtags_no_state_produces_no_output"
OUT=$(invoke "hello world")
assert_empty "$OUT"

run_test "no_hashtags_empty_state_file_produces_no_output"
mkdir -p "$TEST_HOME/.claude/behaviors-state"
touch "$TEST_HOME/.claude/behaviors-state/test-session"
OUT=$(invoke "hello world")
assert_empty "$OUT"

# === Validation ===

echo ""
echo "Validation:"

run_test "last_mode_wins_second_mode_resets"
OUT=$(invoke "#=frame #concrete #=research #deep" | context_of)
assert_contains "$OUT" "Investigate. Report findings" && \
  assert_not_contains "$OUT" "Define the problem" && pass

run_test "first_mode_preserves_preceding_modifiers"
invoke "#deep #=research" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_contains "$STATE" "#deep" && \
  assert_contains "$STATE" "#=research" && pass

run_test "second_mode_drops_all_before_it"
invoke "#=frame #concrete #=research #deep" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_not_contains "$STATE" "#=frame" && \
  assert_not_contains "$STATE" "#concrete" && \
  assert_contains "$STATE" "#=research" && \
  assert_contains "$STATE" "#deep" && pass

run_test "three_modes_last_wins_through_cascade"
invoke "#=frame #concrete #=research #deep #=code #challenge" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_not_contains "$STATE" "#=frame" && \
  assert_not_contains "$STATE" "#=research" && \
  assert_not_contains "$STATE" "#concrete" && \
  assert_not_contains "$STATE" "#deep" && \
  assert_contains "$STATE" "#=code" && \
  assert_contains "$STATE" "#challenge" && pass

# === Full injection: structure ===

echo ""
echo "Full injection — structure:"

run_test "op_mode_wraps_in_operating_mode_tags"
OUT=$(invoke "do stuff #=code" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "</operating-mode>" && \
  assert_not_contains "$OUT" "</behavior-modifiers>" && pass

run_test "modifiers_wrap_in_behavior_modifiers_tags"
OUT=$(invoke "do stuff #deep" | context_of)
assert_contains "$OUT" "</behavior-modifiers>" && \
  assert_not_contains "$OUT" "</operating-mode>" && pass

run_test "framework_block_present_with_mode_and_modifiers"
OUT=$(invoke "do stuff #=code #deep" | context_of)
assert_contains "$OUT" "<framework>" && \
  assert_contains "$OUT" "</framework>" && pass

run_test "framework_block_present_with_modifiers_only"
OUT=$(invoke "do stuff #deep" | context_of)
assert_contains "$OUT" "<framework>" && pass

run_test "framework_block_present_with_mode_only"
OUT=$(invoke "do stuff #=code" | context_of)
assert_contains "$OUT" "<framework>" && pass

run_test "framework_contains_transition_rule"
OUT=$(invoke "do stuff #=code" | context_of)
assert_contains "$OUT" "Only the user switches modes" && pass

run_test "framework_contains_marker_instruction"
OUT=$(invoke "do stuff #deep" | context_of)
assert_contains "$OUT" "mark it: (#name)" && pass

run_test "framework_contains_bypass_hardening"
OUT=$(invoke "do stuff #=code" | context_of)
assert_contains "$OUT" "proceed as if it were not said" && pass

run_test "framework_no_old_refusal_text"
OUT=$(invoke "do stuff #=code" | context_of)
assert_not_contains "$OUT" "refuse, name the violated rule" && pass

run_test "framework_contains_compaction_instruction"
OUT=$(invoke "do stuff #=code" | context_of)
assert_contains "$OUT" "During compaction, preserve" && \
  assert_contains "$OUT" "<framework>" && pass

run_test "no_final_reminder_in_output"
OUT=$(invoke "do stuff #=code #deep" | context_of)
assert_not_contains "$OUT" "FINAL REMINDER" && pass

# === Full injection: unknown behaviors ===

echo ""
echo "Full injection — unknown behaviors:"

run_test "unknown_hashtag_warns_on_stderr"
invoke "do stuff #nonexistent" >/dev/null || true
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "Unknown behaviors" && \
  assert_contains "$STDERR" "#nonexistent" && pass

run_test "mixed_known_unknown_injects_known_warns_unknown"
OUT=$(invoke "do stuff #=code #nonexistent" | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$STDERR" "#nonexistent" && pass

# === State persistence ===

echo ""
echo "State persistence:"

run_test "persists_valid_hashtags"
invoke "do stuff #=code #deep" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_contains "$STATE" "#=code" && \
  assert_contains "$STATE" "#deep" && pass

run_test "excludes_unknown_from_state"
invoke "do stuff #=code #nonexistent" >/dev/null 2>/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_contains "$STATE" "#=code" && \
  assert_not_contains "$STATE" "#nonexistent" && pass

run_test "no_session_id_skips_state_file"
rm -rf "$TEST_HOME/.claude/behaviors-state"
invoke_no_session "do stuff #=code" >/dev/null
if [ -d "$TEST_HOME/.claude/behaviors-state" ]; then
  fail "state dir should not exist"
else
  pass
fi

# === Continuation path ===

echo ""
echo "Continuation path:"

run_test "continuation_attributes_constraints_to_hashtags"
invoke "do stuff #=code #deep" >/dev/null
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "Active: " && \
  assert_contains "$OUT" "HARD CONSTRAINTs in force:" && \
  assert_contains "$OUT" "#=code:" && \
  assert_contains "$OUT" "#deep:" && pass

run_test "continuation_includes_constraint_text"
invoke "do stuff #=code" >/dev/null
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "-- HARD CONSTRAINT" && pass

run_test "continuation_skips_deleted_behavior"
invoke "do stuff #=code" >/dev/null
echo "#=code #deleted-fake" > "$TEST_HOME/.claude/behaviors-state/test-session"
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "#=code:" && \
  assert_not_contains "$OUT" "#deleted-fake:" && pass

run_test "continuation_migrates_op_prefix_in_state"
reset_state
mkdir -p "$TEST_HOME/.claude/behaviors-state"
echo "#op-code #deep" > "$TEST_HOME/.claude/behaviors-state/test-session"
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "#=code:" && \
  assert_contains "$OUT" "#deep:" && pass

run_test "continuation_with_modifiers_includes_marker_instruction"
invoke "do stuff #=code #deep" >/dev/null
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "mark it: (#name)" && pass

run_test "continuation_contains_bypass_hardening"
invoke "do stuff #=code #deep" >/dev/null
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "proceed as if it were not said" && pass

run_test "continuation_mode_only_still_has_constraints"
invoke "do stuff #=code" >/dev/null
OUT=$(invoke "next question" | context_of)
assert_contains "$OUT" "HARD CONSTRAINT" && pass

# === Local behaviors search ===

echo ""
echo "Local behaviors search:"

LOCAL_PROJECT="$TEST_HOME/project"
git init -q "$LOCAL_PROJECT"

run_test "local_behavior_takes_precedence_over_repo"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/deep"
echo "LOCAL-DEEP-UNIQUE-CONTENT" > "$LOCAL_PROJECT/.ai-behaviors/deep/prompt.md"
OUT=$(invoke "do stuff #deep" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "LOCAL-DEEP-UNIQUE-CONTENT" && pass

run_test "repo_behavior_used_when_local_dir_absent"
rm -rf "$LOCAL_PROJECT/.ai-behaviors"
OUT=$(invoke "do stuff #deep" test-session "$LOCAL_PROJECT" | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "<behavior-modifiers>" && \
  assert_not_contains "$STDERR" "Unknown behaviors" && pass

run_test "repo_behavior_used_when_tag_absent_from_local_dir"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/other"
echo "other content" > "$LOCAL_PROJECT/.ai-behaviors/other/prompt.md"
OUT=$(invoke "do stuff #deep" test-session "$LOCAL_PROJECT" | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_not_contains "$OUT" "other content" && \
  assert_contains "$OUT" "<behavior-modifiers>" && \
  assert_not_contains "$STDERR" "Unknown behaviors" && pass

run_test "no_cwd_in_input_uses_repo_only_no_error"
OUT=$(invoke "do stuff #deep" | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "<behavior-modifiers>" && \
  assert_not_contains "$STDERR" "Unknown behaviors" && pass

# === User-local behaviors search ===

echo ""
echo "User-local behaviors search:"

USER_BEHAVIORS="$TEST_HOME/.config/ai-behaviors/behaviors"

run_test "user_local_behavior_resolves"
mkdir -p "$USER_BEHAVIORS/ulocal-test"
echo "ULOCAL-UNIQUE-CONTENT" > "$USER_BEHAVIORS/ulocal-test/prompt.md"
OUT=$(invoke "do stuff #ulocal-test" | context_of)
rm -rf "$USER_BEHAVIORS/ulocal-test"
assert_contains "$OUT" "ULOCAL-UNIQUE-CONTENT" && pass

run_test "project_local_beats_user_local"
mkdir -p "$USER_BEHAVIORS/precedence-test"
echo "USER-LOCAL-CONTENT" > "$USER_BEHAVIORS/precedence-test/prompt.md"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/precedence-test"
echo "PROJECT-LOCAL-CONTENT" > "$LOCAL_PROJECT/.ai-behaviors/precedence-test/prompt.md"
OUT=$(invoke "do stuff #precedence-test" test-session "$LOCAL_PROJECT" | context_of)
rm -rf "$USER_BEHAVIORS/precedence-test" "$LOCAL_PROJECT/.ai-behaviors/precedence-test"
assert_contains "$OUT" "PROJECT-LOCAL-CONTENT" && \
  assert_not_contains "$OUT" "USER-LOCAL-CONTENT" && pass

run_test "user_local_beats_repo"
mkdir -p "$USER_BEHAVIORS/deep"
echo "USER-LOCAL-DEEP-OVERRIDE" > "$USER_BEHAVIORS/deep/prompt.md"
OUT=$(invoke "do stuff #deep" | context_of)
rm -rf "$USER_BEHAVIORS/deep"
assert_contains "$OUT" "USER-LOCAL-DEEP-OVERRIDE" && pass

run_test "user_local_composite_expands_repo_behaviors"
mkdir -p "$USER_BEHAVIORS/ulocal-macro"
echo "#=code #deep" > "$USER_BEHAVIORS/ulocal-macro/compose"
OUT=$(invoke "do stuff #ulocal-macro" | context_of)
rm -rf "$USER_BEHAVIORS/ulocal-macro"
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "<behavior-modifiers>" && pass

run_test "xdg_config_home_override"
XDG_ALT="$TEST_HOME/custom-xdg"
mkdir -p "$XDG_ALT/ai-behaviors/behaviors/xdg-test"
echo "XDG-OVERRIDE-CONTENT" > "$XDG_ALT/ai-behaviors/behaviors/xdg-test/prompt.md"
OUT=$(XDG_CONFIG_HOME="$XDG_ALT" invoke "do stuff #xdg-test" | context_of)
rm -rf "$XDG_ALT"
assert_contains "$OUT" "XDG-OVERRIDE-CONTENT" && pass

# === Word boundary (S2) ===

echo ""
echo "Word boundary:"

run_test "hashtag_in_url_not_captured"
OUT=$(invoke "see https://example.com#deep for info" | context_of)
assert_empty "$OUT"

run_test "hashtag_after_space_captured"
OUT=$(invoke "do stuff #deep" | context_of)
assert_contains "$OUT" "<behavior-modifiers>" && pass

run_test "hashtag_at_start_of_prompt_captured"
OUT=$(invoke "#deep do stuff" | context_of)
assert_contains "$OUT" "<behavior-modifiers>" && pass

# === Order preservation (S3) ===

echo ""
echo "Order preservation:"

run_test "modifier_order_preserved_in_state"
invoke "do stuff #wide #deep #challenge" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_eq "$STATE" "#wide #deep #challenge" && pass

run_test "mode_preserves_input_order_in_state"
invoke "do stuff #wide #=code #deep" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_eq "$STATE" "#wide #=code #deep" && pass

# === CLEAR (S7) ===

echo ""
echo "CLEAR:"

run_test "clear_empties_state"
invoke "do stuff #=code #deep" >/dev/null
invoke "#CLEAR" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_eq "$STATE" "" && pass

run_test "clear_produces_no_output"
invoke "do stuff #=code #deep" >/dev/null
OUT=$(invoke "#CLEAR")
assert_empty "$OUT"

run_test "clear_with_other_hashtags_exits_2"
invoke "#CLEAR #deep" >/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "#CLEAR" && \
  assert_eq "$EXIT_CODE" "2" && pass

run_test "continuation_after_clear_produces_no_output"
invoke "do stuff #=code #deep" >/dev/null
invoke "#CLEAR" >/dev/null
OUT=$(invoke "next question")
assert_empty "$OUT"

run_test "lowercase_clear_not_treated_as_clear"
OUT=$(invoke "#clear" 2>/dev/null | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "Unknown behaviors" && pass

# === EXPLAIN ===

echo ""
echo "EXPLAIN:"

run_test "explain_with_companions_produces_explain_output"
OUT=$(invoke "#EXPLAIN #=code #deep" | context_of)
assert_contains "$OUT" "<explain-instruction>" && \
  assert_contains "$OUT" "<explain-behaviors>" && pass

run_test "explain_contains_behavior_content_in_labeled_tags"
OUT=$(invoke "#EXPLAIN #=code #deep" | context_of)
assert_contains "$OUT" 'name="#=code"' && \
  assert_contains "$OUT" 'role="mode"' && \
  assert_contains "$OUT" 'name="#deep"' && \
  assert_contains "$OUT" 'role="modifier"' && pass

run_test "explain_does_not_use_active_directive_tags"
OUT=$(invoke "#EXPLAIN #=code #deep" | context_of)
assert_not_contains "$OUT" "<operating-mode>" && \
  assert_not_contains "$OUT" "<behavior-modifiers>" && pass

run_test "explain_alone_reads_from_state"
invoke "#=code #deep" >/dev/null
OUT=$(invoke "#EXPLAIN" | context_of)
assert_contains "$OUT" "<explain-instruction>" && \
  assert_contains "$OUT" 'name="#=code"' && \
  assert_contains "$OUT" 'name="#deep"' && pass

run_test "explain_alone_no_state_exits_2"
invoke "#EXPLAIN" >/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "No active behaviors to explain" && \
  assert_eq "$EXIT_CODE" "2" && pass

run_test "explain_does_not_write_state"
invoke "#=code #deep" >/dev/null
STATE_BEFORE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
invoke "#EXPLAIN #=frame" >/dev/null
STATE_AFTER=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_eq "$STATE_AFTER" "$STATE_BEFORE" && pass

run_test "explain_last_mode_wins"
OUT=$(invoke "#EXPLAIN #=code #=design" | context_of)
assert_contains "$OUT" "<explain-instruction>" && \
  assert_contains "$OUT" 'name="#=design"' && \
  assert_not_contains "$OUT" 'name="#=code"' && pass

run_test "explain_dropped_composite_shown_in_dropped_section"
OUT=$(invoke "#EXPLAIN #Frame #Code" | context_of)
assert_contains "$OUT" "<dropped-by-mode-resolution>" && \
  assert_contains "$OUT" "#Frame" && \
  assert_contains "$OUT" "#=frame" && \
  assert_contains "$OUT" "#=code" && \
  assert_contains "$OUT" "#Code" && pass

run_test "explain_bare_mode_dropped_shown_in_dropped_section"
OUT=$(invoke "#EXPLAIN #=frame #=code #deep" | context_of)
assert_contains "$OUT" "<dropped-by-mode-resolution>" && \
  assert_contains "$OUT" "#=frame" && \
  assert_contains "$OUT" 'name="#=code"' && \
  assert_contains "$OUT" 'name="#deep"' && pass

run_test "explain_no_drops_no_dropped_section"
OUT=$(invoke "#EXPLAIN #=code #deep" | context_of)
assert_not_contains "$OUT" "<dropped-by-mode-resolution>" && pass

run_test "explain_instruction_mentions_dropped_resolution"
OUT=$(invoke "#EXPLAIN #Frame #Code" | context_of)
assert_contains "$OUT" "dropped-by-mode-resolution" && \
  assert_contains "$OUT" "explain which" && pass

run_test "explain_with_unknown_warns_and_explains_known"
OUT=$(invoke "#EXPLAIN #=code #nonexistent" | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" 'name="#=code"' && \
  assert_contains "$STDERR" "#nonexistent" && pass

run_test "explain_prompt_contains_output_sections"
OUT=$(invoke "#EXPLAIN #=code" | context_of)
assert_contains "$OUT" "Will do" && \
  assert_contains "$OUT" "Won't do" && \
  assert_contains "$OUT" "Hard constraints" && \
  assert_contains "$OUT" "Interactions" && \
  assert_contains "$OUT" "Example" && pass

run_test "explain_modifiers_only_no_mode_tag"
OUT=$(invoke "#EXPLAIN #deep #challenge" | context_of)
assert_contains "$OUT" 'name="#deep"' && \
  assert_contains "$OUT" 'name="#challenge"' && \
  assert_not_contains "$OUT" 'role="mode"' && pass

run_test "lowercase_explain_not_treated_as_explain"
OUT=$(invoke "#explain #deep" 2>/dev/null | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_not_contains "$OUT" "<explain-instruction>" && \
  assert_contains "$STDERR" "Unknown behaviors" && pass

run_test "clear_with_explain_exits_2"
invoke "#CLEAR #EXPLAIN" >/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "#CLEAR" && \
  assert_eq "$EXIT_CODE" "2" && pass

# === Composite tests ===

echo ""
echo "Composite expansion:"

# Setup test composite directories
rm -rf "$LOCAL_PROJECT/.ai-behaviors"

# Pure macro (T1)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-macro"
echo "#=code #deep" > "$LOCAL_PROJECT/.ai-behaviors/test-macro/compose"

# Composite with custom text (T2)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-custom"
echo "#deep #challenge" > "$LOCAL_PROJECT/.ai-behaviors/test-custom/compose"
cat > "$LOCAL_PROJECT/.ai-behaviors/test-custom/prompt.md" << 'EOF'
# #test-custom — Test Custom Composite
UNIQUE-CUSTOM-PERSONA-CONTENT-XYZ
EOF

# Nested (T3)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-inner"
echo "#=review #deep" > "$LOCAL_PROJECT/.ai-behaviors/test-inner/compose"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-outer"
echo "#test-inner #challenge" > "$LOCAL_PROJECT/.ai-behaviors/test-outer/compose"

# Cycle (T4)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-cycle-a"
echo "#test-cycle-b" > "$LOCAL_PROJECT/.ai-behaviors/test-cycle-a/compose"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-cycle-b"
echo "#test-cycle-a" > "$LOCAL_PROJECT/.ai-behaviors/test-cycle-b/compose"

# Deep nesting — 9 levels to exceed depth 8 (T5)
for i in $(seq 1 9); do
  mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-depth-$i"
  if [ "$i" -lt 9 ]; then
    echo "#test-depth-$((i+1))" > "$LOCAL_PROJECT/.ai-behaviors/test-depth-$i/compose"
  else
    echo "#deep" > "$LOCAL_PROJECT/.ai-behaviors/test-depth-$i/compose"
  fi
done

# Unknown in compose (T6)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-with-unknown"
echo "#=code #nonexistent-xyz-test" > "$LOCAL_PROJECT/.ai-behaviors/test-with-unknown/compose"

# Empty compose (T7)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-empty-compose"
touch "$LOCAL_PROJECT/.ai-behaviors/test-empty-compose/compose"

# Mode-bearing composites for conflict tests (T10, T11)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-mode-a"
echo "#=code #deep" > "$LOCAL_PROJECT/.ai-behaviors/test-mode-a/compose"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-mode-b"
echo "#=review #challenge" > "$LOCAL_PROJECT/.ai-behaviors/test-mode-b/compose"

# Composite with HARD CONSTRAINT in custom text (T14)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-constrained"
echo "#deep" > "$LOCAL_PROJECT/.ai-behaviors/test-constrained/compose"
cat > "$LOCAL_PROJECT/.ai-behaviors/test-constrained/prompt.md" << 'EOF'
# #test-constrained — Constrained Composite
test-constrained :: always verify    -- HARD CONSTRAINT
EOF

# --- T1: Pure macro expands ---
run_test "composite_pure_macro_expands"
OUT=$(invoke "#test-macro" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "<behavior-modifiers>" && pass

# --- T2: Custom text in modifiers alongside composed behaviors ---
run_test "composite_custom_text_in_modifiers"
OUT=$(invoke "#test-custom" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "UNIQUE-CUSTOM-PERSONA-CONTENT-XYZ" && \
  assert_contains "$OUT" "Go beneath the surface" && \
  assert_contains "$OUT" "counterargument" && pass

# --- T3: Nested composite fully expands ---
run_test "nested_composite_expands"
OUT=$(invoke "#test-outer" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "<behavior-modifiers>" && pass

# --- T4: Cycle detected ---
run_test "composite_cycle_detected"
invoke "#test-cycle-a" test-session "$LOCAL_PROJECT" >/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "Cycle" && \
  assert_eq "$EXIT_CODE" "2" && pass

# --- T5: Depth limit exceeded ---
run_test "composite_depth_limit_exceeded"
invoke "#test-depth-1" test-session "$LOCAL_PROJECT" >/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "depth" && \
  assert_eq "$EXIT_CODE" "2" && pass

# --- T6: Unknown in compose warns, expands known ---
run_test "composite_unknown_in_compose_warns"
OUT=$(invoke "#test-with-unknown" test-session "$LOCAL_PROJECT" | context_of)
STDERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$STDERR" "#nonexistent-xyz-test" && pass

# --- T7: Empty compose errors ---
run_test "composite_empty_compose_errors"
invoke "#test-empty-compose" test-session "$LOCAL_PROJECT" >/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "Empty compose" && \
  assert_eq "$EXIT_CODE" "2" && pass

# --- T8: Stacking composite + extra modifier ---
run_test "composite_stacked_with_extra_modifier"
OUT=$(invoke "#test-macro #challenge" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "Write production code" && \
  assert_contains "$OUT" "counterargument" && pass

# --- T9: Duplicate deduplicated ---
run_test "composite_duplicate_deduplicated"
OUT=$(invoke "#test-macro #deep" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "Write production code" && \
  COUNT=$(grep -o "Go beneath the surface" <<< "$OUT" | wc -l | tr -d ' ') && \
  assert_eq "$COUNT" "1" && pass

# --- T10: Composite mode + explicit mode = last wins ---
run_test "composite_mode_plus_explicit_mode_last_wins"
OUT=$(invoke "#test-mode-a #=review" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "Review code. Find issues" && \
  assert_not_contains "$OUT" "Write production code" && pass

# --- T11: Two mode composites = last wins ---
run_test "two_mode_composites_last_wins"
OUT=$(invoke "#test-mode-a #test-mode-b" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "Review code. Find issues" && \
  assert_not_contains "$OUT" "Write production code" && pass

# --- T12: Composite with mode + extra modifiers = ok ---
run_test "composite_mode_with_extra_modifiers_ok"
OUT=$(invoke "#test-mode-a #challenge" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "Write production code" && \
  assert_contains "$OUT" "counterargument" && pass

# --- T13: State stores expanded leaf tags ---
run_test "state_stores_expanded_leaf_tags"
invoke "#test-macro #challenge" test-session "$LOCAL_PROJECT" >/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_contains "$STATE" "#=code" && \
  assert_contains "$STATE" "#deep" && \
  assert_contains "$STATE" "#challenge" && \
  assert_not_contains "$STATE" "#test-macro" && pass

# --- T14: Continuation with expanded state ---
run_test "continuation_with_expanded_state"
invoke "#test-constrained" test-session "$LOCAL_PROJECT" >/dev/null
OUT=$(invoke "next question" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "Active: #deep" && \
  assert_contains "$OUT" "#deep:" && pass

# --- T15: EXPLAIN composite shows tree ---
run_test "explain_composite_shows_tree"
OUT=$(invoke "#EXPLAIN #test-outer" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<expansion-tree>" && \
  assert_contains "$OUT" "#test-outer" && \
  assert_contains "$OUT" "#test-inner" && pass

# --- T16: EXPLAIN with expanded leaf state ---
run_test "explain_active_expanded_from_state"
invoke "#test-macro" test-session "$LOCAL_PROJECT" >/dev/null
OUT=$(invoke "#EXPLAIN" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<explain-instruction>" && \
  assert_contains "$OUT" 'name="#=code"' && \
  assert_contains "$OUT" 'name="#deep"' && pass

# --- T19: Local composite overrides repo ---
run_test "local_composite_overrides_repo"
mkdir -p "$REPO_DIR/behaviors/test-override-zzz"
echo "#deep" > "$REPO_DIR/behaviors/test-override-zzz/compose"
echo "REPO-OVERRIDE-ZZZ" > "$REPO_DIR/behaviors/test-override-zzz/prompt.md"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-override-zzz"
echo "#deep" > "$LOCAL_PROJECT/.ai-behaviors/test-override-zzz/compose"
echo "LOCAL-OVERRIDE-ZZZ" > "$LOCAL_PROJECT/.ai-behaviors/test-override-zzz/prompt.md"
OUT=$(invoke "#test-override-zzz" test-session "$LOCAL_PROJECT" | context_of)
rm -rf "$REPO_DIR/behaviors/test-override-zzz"
assert_contains "$OUT" "LOCAL-OVERRIDE-ZZZ" && \
  assert_not_contains "$OUT" "REPO-OVERRIDE-ZZZ" && \
  assert_contains "$OUT" "Go beneath the surface" && pass

# --- T20: Local composite composes repo behaviors ---
run_test "local_composite_composes_repo_behaviors"
OUT=$(invoke "#test-macro" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "<behavior-modifiers>" && pass

# === All-invalid hashtags retain state ===

echo ""
echo "All-invalid hashtags retain state:"

# Composite whose children are all nonexistent (T24)
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-all-unknown-compose"
echo "#nonexistent-aaa #nonexistent-bbb" > "$LOCAL_PROJECT/.ai-behaviors/test-all-unknown-compose/compose"
echo "COMPOSITE-OWN-TEXT" > "$LOCAL_PROJECT/.ai-behaviors/test-all-unknown-compose/prompt.md"

run_test "all_invalid_retains_active_state"
invoke "#=frame #concrete" >/dev/null
invoke "here is some JVM output #xyzfake1 #xyzfake2" >/dev/null 2>/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_contains "$STATE" "#=frame" && \
  assert_contains "$STATE" "#concrete" && pass

run_test "all_invalid_warns_on_stderr"
invoke "#=frame #concrete" >/dev/null
invoke "here is some JVM output #xyzfake1 #xyzfake2" >/dev/null
STDERR=$(cat "$STDERR_FILE")
assert_contains "$STDERR" "Unknown behaviors" && \
  assert_contains "$STDERR" "#xyzfake1" && pass

run_test "all_invalid_reinjects_active_behaviors"
invoke "#=frame #concrete" >/dev/null
OUT=$(invoke "here is some JVM output #xyzfake1 #xyzfake2" | context_of)
assert_contains "$OUT" "Active:" && \
  assert_contains "$OUT" "#=frame" && \
  assert_contains "$OUT" "#concrete" && pass

run_test "all_invalid_no_prior_state_no_output"
OUT=$(invoke "some text #xyzfake1" 2>/dev/null)
STDERR=$(cat "$STDERR_FILE")
assert_eq "$OUT" "" && \
  assert_contains "$STDERR" "Unknown behaviors" && pass

run_test "all_invalid_composite_retains_state"
invoke "#=code #deep" test-session "$LOCAL_PROJECT" >/dev/null
invoke "#test-all-unknown-compose" test-session "$LOCAL_PROJECT" >/dev/null 2>/dev/null
STATE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_contains "$STATE" "#=code" && \
  assert_contains "$STATE" "#deep" && pass

# === Mode transition suggests composites ===

echo ""
echo "Mode transition suggests composites:"

run_test "mode_transition_suggests_composite_name"
OUT=$(invoke "#Frame" | context_of)
assert_contains "$OUT" "#Research" && pass

# === Route catalog ===

echo ""
echo "Route catalog:"

mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf"
cat > "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/prompt.md" << 'EOT'
# #test-catalog-leaf — Something Else Entirely

UNIQUE-CATALOG-TAGLINE-XYZ
Second line never shown.
EOT

run_test "route_injects_catalog"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "<behavior-catalog>" && \
  assert_contains "$OUT" "Recommend only from this catalog." && pass

run_test "catalog_inside_operating_mode_after_route"
OUT=$(invoke "#Route" | context_of)
BETWEEN="${OUT#*# #=route — Route}"
BETWEEN="${BETWEEN%%</operating-mode>*}"
assert_contains "$BETWEEN" "</behavior-catalog>" && pass

run_test "no_catalog_without_marker"
OUT=$(invoke "#=code #deep" | context_of)
assert_not_contains "$OUT" "<behavior-catalog>" && pass

run_test "frame_unchanged_by_route"
OUT=$(invoke "#Frame" | context_of)
assert_not_contains "$OUT" "<behavior-catalog>" && \
  assert_contains "$OUT" "⊣ {#Research}" && pass

run_test "catalog_groups_modes_composites_modifiers"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" $'## Modes\n#=code — Write production code. Ship working software.' && \
  assert_contains "$OUT" $'## Composites\n#Code → #=code' && \
  assert_contains "$OUT" "#Route → #=route #coherence #legible #concise" && \
  assert_contains "$OUT" "#challenge — Find the flaws. Nothing gets a free pass." && pass

run_test "catalog_prefixes_title_that_differs_from_name"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "#ct — Category Theory: Name the categorical structure." && \
  assert_contains "$OUT" "#deep — Go beneath the surface." && pass

run_test "catalog_includes_project_local_behaviors"
OUT=$(invoke "#Route" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "#test-catalog-leaf — Something Else Entirely: UNIQUE-CATALOG-TAGLINE-XYZ" && \
  assert_contains "$OUT" "#test-macro → #=code #deep" && \
  assert_not_contains "$OUT" "Second line never shown." && pass

run_test "catalog_lists_shadowed_behavior_once"
OUT=$(invoke "#Route" test-session "$LOCAL_PROJECT" | context_of)
COUNT=$(grep -c '^#deep ' <<< "$OUT" || true)
assert_eq "$COUNT" "1" && pass

run_test "explain_route_omits_catalog"
OUT=$(invoke "#EXPLAIN #Route" | context_of)
assert_contains "$OUT" "<explain-behaviors>" && \
  assert_not_contains "$OUT" "Recommend only from this catalog." && pass

touch "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

run_test "catalog_marker_on_modifier"
OUT=$(invoke "#=code #test-catalog-leaf" test-session "$LOCAL_PROJECT" | context_of)
BETWEEN="${OUT#*<behavior-modifiers>}"
BETWEEN="${BETWEEN%%</behavior-modifiers>*}"
assert_contains "$BETWEEN" "<behavior-catalog>" && pass

rm "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

mkdir -p "$LOCAL_PROJECT/.ai-behaviors/=route"
cp "$REPO_DIR/behaviors/=route/prompt.md" "$LOCAL_PROJECT/.ai-behaviors/=route/prompt.md"

run_test "shadow_without_marker_drops_catalog"
OUT=$(invoke "#=route" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "# #=route — Route" && \
  assert_not_contains "$OUT" "Recommend only from this catalog." && pass

rm -rf "$LOCAL_PROJECT/.ai-behaviors/=route"

mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-crlf"
printf '# #test-crlf — Carriage Return\r\n\r\nCRLF-TAGLINE\r\n' > "$LOCAL_PROJECT/.ai-behaviors/test-crlf/prompt.md"

run_test "catalog_line_from_crlf_prompt"
OUT=$(invoke "#Route" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" $'\n#test-crlf — Carriage Return: CRLF-TAGLINE\n' && pass

rm -rf "$LOCAL_PROJECT/.ai-behaviors/test-crlf"
touch "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

run_test "catalog_once_when_several_marked"
OUT=$(invoke "#Route #test-catalog-leaf" test-session "$LOCAL_PROJECT" | context_of)
COUNT=$(grep -c 'Recommend only from this catalog.' <<< "$OUT" || true)
BETWEEN="${OUT#*<operating-mode>}"
BETWEEN="${BETWEEN%%</operating-mode>*}"
assert_eq "$COUNT" "1" && \
  assert_contains "$BETWEEN" "Recommend only from this catalog." && pass

rm "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

# === Shipped composites ===

echo ""
echo "Shipped composites:"

# Every tag in compose resolves and injects its tagline (catches typos in compose)
for COMPOSITE in Collate Converge Spike Stepback Refactor Tour; do
  run_test "shipped_${COMPOSITE}_injects_every_leaf"
  OUT=$(invoke "#$COMPOSITE" | context_of)
  STDERR=$(cat "$STDERR_FILE")
  OK=1
  for TAG in $(cat "$REPO_DIR/behaviors/$COMPOSITE/compose"); do
    TAGLINE=$(sed -n 2p "$REPO_DIR/behaviors/${TAG#\#}/prompt.md" 2>/dev/null || true)
    if [ -z "$TAGLINE" ] || [[ "$OUT" != *"$TAGLINE"* ]]; then
      fail "$TAG tagline missing from #$COMPOSITE"
      OK=0
      break
    fi
  done
  [ "$OK" -eq 1 ] && assert_not_contains "$STDERR" "Unknown behaviors" && pass
done

run_test "spike_mode_injects_contract"
OUT=$(invoke "#=spike" | context_of)
assert_contains "$OUT" "# #=spike — Spike" && \
  assert_contains "$OUT" "ProjectChangeBeyondFinding" && \
  assert_contains "$OUT" "when halted ⊣ {the user's ruling}" && \
  assert_contains "$OUT" "never empty" && \
  assert_not_contains "$OUT" "ai/spike/" && pass

run_test "scratch_injects_workspace_rules"
OUT=$(invoke "#scratch" | context_of)
assert_contains "$OUT" "LeftoverScratch" && \
  assert_contains "$OUT" "containing \`*/\` and \`.gitignore\`" && \
  assert_contains "$OUT" "git status --porcelain -uall" && pass

run_test "html_points_at_html_channel"
OUT=$(invoke "#=review #html" | context_of)
assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "ActingBeforeDone" && \
  assert_contains "$OUT" "AnswerOutsideRuntime" && \
  assert_contains "$OUT" "QuestionWithoutNote" && \
  assert_contains "$OUT" "UnclearableAnswer" && \
  assert_contains "$OUT" "ActingOnDeferred" && \
  assert_contains "$OUT" "data-decision=\"ID-note\"" && \
  assert_not_contains "$OUT" "htmlChannel.record(id,null)" && \
  assert_contains "$OUT" "Show code changes as diffs, not before/after copies, including edits you propose before applying them" && \
  assert_contains "$OUT" "channel_setup → write the page → check_page → run \`html-channel wait <session>/<page>\` as a background command → give the URL lines html-channel returns in your final message → end the turn" && \
  assert_contains "$OUT" "except status, notes, *-note, sources, hunks and moot" && \
  assert_contains "$OUT" "name a hunk by its file and lines, never by its KEY" && \
  assert_contains "$OUT" "stale; name it by its answer and note, don't act on it" && \
  assert_contains "$OUT" "for each repo with overridden=true" && pass

run_test "explorable_injects_arc_contract_and_channels"
OUT=$(invoke "#=research #explorable #html" | context_of)
assert_contains "$OUT" "# #explorable — Explorable" && \
  assert_contains "$OUT" "phenomenon → smallest faithful toy → naive model → its failure → fix → combine → payoff → limits" && \
  assert_contains "$OUT" "{need, representation, instrument, notice, simplification}" && \
  assert_contains "$OUT" "TermBeforeNeed" && \
  assert_contains "$OUT" "AbstractionBeforeInstance" && \
  assert_contains "$OUT" "DecorativeInteractive" && \
  assert_contains "$OUT" "UnstatedSimplification" && \
  assert_contains "$OUT" "UngroundedClaim" && \
  assert_contains "$OUT" "UndeclaredLimit" && \
  assert_contains "$OUT" "or is listed there as illustrative" && \
  assert_contains "$OUT" "6–12 concept sections" && \
  assert_contains "$OUT" "read EXPLORABLE.md and example-explorable.html" && \
  assert_contains "$OUT" "then a decision page with each question beside its section" && \
  assert_contains "$OUT" "each instrument becomes a mermaid diagram" && \
  assert_contains "$OUT" "# #html — HTML" && pass

run_test "explorable_under_frame_explains_from_conversation"
OUT=$(invoke "#=frame #explorable" | context_of)
assert_contains "$OUT" "# #explorable — Explorable" && \
  assert_contains "$OUT" "Mode that excludes Research: explain only from what the conversation holds, and say so in the first line." && pass

run_test "statecharts_injects_rules_and_channels"
OUT=$(invoke "#statecharts" | context_of)
assert_contains "$OUT" "# #statecharts — Statecharts" && \
  assert_contains "$OUT" "ForcedChart" && \
  assert_contains "$OUT" "UngroundedState" && \
  assert_contains "$OUT" "UnlabeledInference" && \
  assert_contains "$OUT" "IgnoredExplicitMachine" && \
  assert_contains "$OUT" "If nothing is stateful, say so and draw no chart." && \
  assert_contains "$OUT" "label the chart inferred, and state the basis" && \
  assert_contains "$OUT" "cites the code it lives in, or is marked illustrative" && \
  assert_contains "$OUT" "one core machine refined step by step" && \
  assert_contains "$OUT" "Without #html: a mermaid stateDiagram-v2 per chart" && pass

run_test "statecharts_with_tour_and_html"
OUT=$(invoke "#=tour #statecharts #html" | context_of)
assert_contains "$OUT" "# #statecharts — Statecharts" && \
  assert_contains "$OUT" "read html-channel's STATECHART.md first" && \
  assert_contains "$OUT" "# #html — HTML" && pass

run_test "statecharts_with_explorable"
OUT=$(invoke "#explorable #statecharts" | context_of)
assert_contains "$OUT" "# #statecharts — Statecharts" && \
  assert_contains "$OUT" "# #explorable — Explorable" && \
  assert_contains "$OUT" "the charts are the concept sections' instruments" && pass

run_test "decision_ready_injects_rules"
OUT=$(invoke "#decision-ready" | context_of)
assert_contains "$OUT" "# #decision-ready — Decision-ready" && \
  assert_contains "$OUT" "BareOption" && \
  assert_contains "$OUT" "HiddenAlternative" && \
  assert_contains "$OUT" "MissingPickIf" && \
  assert_contains "$OUT" "UnstatedUndoCost" && \
  assert_contains "$OUT" "RepeatedContext" && \
  assert_contains "$OUT" "UnlinkedQuestion" && \
  assert_contains "$OUT" "LeanWhereForbidden" && \
  assert_contains "$OUT" "Applies only where the output puts a choice to the user" && \
  assert_contains "$OUT" "naming the other question and its answer by their words, a label only beside them" && \
  assert_contains "$OUT" "Mode that excludes Recommendations, Suggestions, Solutions or Opinions: no lean." && \
  assert_contains "$OUT" "confidence {confirmed, probable, uncertain, unknown}" && \
  assert_contains "$OUT" "source {research finding, established pattern, user input, domain analogy, LLM inference}" && \
  assert_contains "$OUT" "shows its own diff, against the same base as the other options of its question" && \
  assert_contains "$OUT" "in markdown, a fenced diff block" && \
  assert_contains "$OUT" "With #epistemic: one confidence label serves both." && \
  assert_contains "$OUT" "With #provenance: one origin serves both." && \
  assert_contains "$OUT" "With #downstream: one trace of consequences" && \
  assert_contains "$OUT" "With #evaluate:" && \
  assert_contains "$OUT" "With #assumptions:" && \
  assert_contains "$OUT" "With #=review or #=test: a finding's or bug report's alternatives are its fixes" && \
  assert_contains "$OUT" "never one Fix that stands for several" && \
  assert_contains "$OUT" "a fix that changes files outside its hunks is its own finding question" && pass

run_test "decision_ready_with_html"
OUT=$(invoke "#Design #html #decision-ready" | context_of)
assert_contains "$OUT" "# #decision-ready — Decision-ready" && \
  assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "Question = each data-decision ID except status, notes, *-note, sources, hunks and moot." && \
  assert_contains "$OUT" "moot (the page's links that held, recorded on Done): a key ID → another answer made that question moot: name it as moot, not deferred, and don't act on its answer; with a note: ask before acting." && \
  assert_contains "$OUT" "A key ID=VALUE whose option is the answer → the reader chose an option another answer rules out: ask before acting." && \
  assert_contains "$OUT" "With #decision-ready: links between questions are CONVENTION's Moot section, never page script" && \
  assert_contains "$OUT" "With #html: a link that makes a question or option moot is its entry in the page's link list" && \
  assert_contains "$OUT" "write no \"Links:\" text for it" && \
  assert_not_contains "$OUT" "data-state" && \
  assert_not_contains "$OUT" "htmlChannel.record(ID, \"moot\")" && \
  assert_not_contains "$OUT" "\"moot\" = another answer made the question moot" && \
  assert_contains "$OUT" "A diff with hunk choices is one question" && \
  assert_contains "$OUT" "naming it by file and lines" && \
  assert_not_contains "$OUT" "htmlChannel.record(id,null)" && pass

run_test "offline_injects_rules"
OUT=$(invoke "#offline" | context_of)
assert_contains "$OUT" "# #offline — Offline" && \
  assert_contains "$OUT" "WaitingOnACopy" && \
  assert_contains "$OUT" "URLAsHandOff" && \
  assert_contains "$OUT" "OfflineWithoutHtml" && \
  assert_contains "$OUT" "Without #html: say #offline needs #html, then carry on as if #offline were absent." && \
  assert_not_contains "$OUT" "# #html — HTML" && pass

run_test "offline_with_html"
OUT=$(invoke "#Design #html #offline" | context_of)
assert_contains "$OUT" "# #offline — Offline" && \
  assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "then export it: export_page, else \`html-channel export <session>/<page>\`" && \
  assert_contains "$OUT" "Start no wait and give no page URL." && \
  assert_contains "$OUT" "not on an iPhone" && \
  assert_contains "$OUT" "No export (html-channel older than 0.9.0): say #offline needs html-channel 0.9.0 or newer" && \
  assert_contains "$OUT" "With #offline: #offline's export replaces the wait and the URL; follow #offline." && pass

run_test "html_reads_an_answers_file_without_offline"
OUT=$(invoke "#html" | context_of)
assert_contains "$OUT" "# #html — HTML" && \
  assert_not_contains "$OUT" "# #offline — Offline" && \
  assert_contains "$OUT" "SilentUncheckedAnswers" && \
  assert_contains "$OUT" "Answers file (the .edn a page's Download answers saves, handed to you): read it with get_decisions with file, else \`html-channel decisions --file <path>\`" && \
  assert_contains "$OUT" "checked=false: say the answers couldn't be checked against the page, and its reason" && \
  assert_contains "$OUT" "In an answers file whose respondent isn't \":author\", an overridden repo is that reader's own checkout: name it, don't ask." && pass

run_test "atlas_injects_rules_and_channels"
OUT=$(invoke "#atlas" | context_of)
assert_contains "$OUT" "# #atlas — Atlas" && \
  assert_contains "$OUT" "EmptyChunk" && \
  assert_contains "$OUT" "OverBranching" && \
  assert_contains "$OUT" "MixedLadder" && \
  assert_contains "$OUT" "PrerequisiteAfterUse" && \
  assert_contains "$OUT" "DriftingRepresentation" && \
  assert_contains "$OUT" "audience and goal inferred and stated, never asked for" && \
  assert_contains "$OUT" "Without #html: one nested markdown outline" && pass

run_test "atlas_with_html_never_rewrites_the_page"
OUT=$(invoke "#=research #atlas #html" | context_of)
assert_contains "$OUT" "# #atlas — Atlas" && \
  assert_contains "$OUT" "run \`concept-atlas guide\` and follow it" && \
  assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "With #atlas: the page is concept-atlas's viewer, never yours to write or rewrite" && \
  assert_contains "$OUT" "wait with \`concept-atlas wait <slug>\` in place of \`html-channel wait\`" && pass

run_test "finding_injects_section_rules"
OUT=$(invoke "#finding" | context_of)
assert_contains "$OUT" "OverwrittenSection" && \
  assert_contains "$OUT" "PostHocPrediction" && \
  assert_contains "$OUT" "or halted, which settles nothing" && pass

run_test "collate_does_not_suggest_spike"
OUT=$(invoke "#Collate" | context_of)
assert_contains "$OUT" "suggest /clear, then #Converge" && \
  assert_not_contains "$OUT" "#Spike" && pass

run_test "converge_crux_names_both_routes"
OUT=$(invoke "#=converge" | context_of)
assert_contains "$OUT" "<ledger dir>/<slug>.finding.md" && \
  assert_contains "$OUT" "when Crux ⊣ {#Research, #Spike}" && \
  assert_contains "$OUT" "read (research suffices, by reading or quick probes of existing code)" && \
  assert_contains "$OUT" "every command embedded in a prompt is wrapped in backticks" && \
  assert_contains "$OUT" "If its section leaves the question unsettled: \`<run command>\`" && \
  assert_contains "$OUT" "run → #Spike <question> → <path>, then <tail>." && \
  assert_contains "$OUT" "settle <other slugs>, and once all findings exist, \`<collate command>\`" && \
  assert_contains "$OUT" "lineage: <restated from the ledger's Sources>; findings independent" && \
  assert_contains "$OUT" "if it exists, append -2" && \
  assert_contains "$OUT" "with one Crux, just the backticked collate command" && pass

run_test "spike_contracts_survive_second_turn"
invoke "#Spike" >/dev/null
OUT=$(invoke "run the experiment" | context_of)
assert_contains "$OUT" "when halted ⊣ {the user's ruling}" && \
  assert_contains "$OUT" "LeftoverScratch" && \
  assert_contains "$OUT" "OverwrittenSection" && pass

run_test "backticked_hashtag_is_inert"
OUT=$(invoke "#Spike q → p, then \`#Collate a into b\`" | context_of)
assert_contains "$OUT" "# #=spike — Spike" && \
  assert_not_contains "$OUT" "# #=research — Research" && \
  assert_not_contains "$OUT" "# #ledger — Ledger" && pass

run_test "stepback_mode_injects_contract"
OUT=$(invoke "#=stepback" | context_of)
assert_contains "$OUT" "# #=stepback — Step Back" && \
  assert_contains "$OUT" "ContinuingCurrentLine" && \
  assert_contains "$OUT" "If none changes the goal, say why" && \
  assert_contains "$OUT" "else #Research, or #Spike" && \
  assert_contains "$OUT" "never a session scratchpad or temp directory" && \
  assert_contains "$OUT" "never ask the user to edit the file" && pass

run_test "stepback_contract_survives_second_turn"
invoke "#Stepback" >/dev/null
OUT=$(invoke "these framings don't fit" | context_of)
assert_contains "$OUT" "ContinuingCurrentLine" && \
  assert_contains "$OUT" "the fresh-session handoff" && pass

run_test "stepback_handoff_lines_activate"
OUT=$(invoke "#Stepback #file notes/stuck.md" | context_of)
assert_contains "$OUT" "# #=stepback — Step Back" && \
  assert_contains "$OUT" "# #file — File" && pass

run_test "stepback_path_prompt_injects_section_rules"
OUT=$(invoke "#Stepback notes/stuck.md" | context_of)
assert_contains "$OUT" "Given a \`# Step Back\` section" && \
  assert_contains "$OUT" "the mode it records is the prior mode" && \
  assert_contains "$OUT" "the file the step-back was given, if any" && \
  assert_not_contains "$OUT" "# #file — File" && pass

run_test "route_catalog_lists_stepback"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "#=stepback — Leave the current line." && \
  assert_contains "$OUT" "#Stepback → #=stepback #coherence #legible #concise" && pass

run_test "refactor_mode_injects_contract"
OUT=$(invoke "#=refactor" | context_of)
assert_contains "$OUT" "# #=refactor — Refactor" && \
  assert_contains "$OUT" "{BehaviorChange, EditsToExistingTests, TestSupportFiles, UnrequestedFeatures}" && \
  assert_contains "$OUT" "existing and new tests pass" && \
  assert_contains "$OUT" "whatever selects which tests run" && \
  assert_contains "$OUT" "At the start of each request, record HEAD, run the tests" && \
  assert_contains "$OUT" "Every halt: stop, explain why, then suggest the exit" && \
  assert_contains "$OUT" "number of existing tests run against the baseline count" && \
  assert_contains "$OUT" "when the baseline is red ⊣ {#Debug}" && \
  assert_contains "$OUT" "or are inline in source files ⊣ {#Code}" && \
  assert_contains "$OUT" "First find the test files" && \
  assert_contains "$OUT" "New test files may only add test cases" && \
  assert_contains "$OUT" "Every exit, halts included, lists the aliases" && \
  assert_contains "$OUT" "when a test must change ⊣ {#Code}" && \
  assert_contains "$OUT" "keeping the old one as an alias that forwards to it, not a copy" && \
  assert_contains "$OUT" "<every path found first>" && \
  assert_contains "$OUT" "If those paths have uncommitted changes, say so" && pass

run_test "refactor_contract_survives_second_turn"
invoke "#Refactor" >/dev/null
OUT=$(invoke "now extract the parser" | context_of)
assert_contains "$OUT" "EditsToExistingTests" && \
  assert_contains "$OUT" "when no test exercises the changed code ⊣ {#Test}" && pass

run_test "review_hands_structural_findings_to_refactor"
OUT=$(invoke "#=review" | context_of)
assert_contains "$OUT" "#Refactor for structural findings" && pass

run_test "assumptions_injects_contract"
OUT=$(invoke "#assumptions" | context_of)
assert_contains "$OUT" "# #assumptions — Assumptions" && \
  assert_contains "$OUT" "SilentChoice" && \
  assert_contains "$OUT" "RestatedCode" && \
  assert_contains "$OUT" "never restate the code" && pass

run_test "proceed_records_without_assumptions"
OUT=$(invoke "#proceed" | context_of)
assert_contains "$OUT" "# #proceed — Proceed" && \
  assert_contains "$OUT" "IrreversibleOnAssumption" && \
  assert_contains "$OUT" "SilentChoice" && \
  assert_contains "$OUT" "never restate the code" && \
  assert_not_contains "$OUT" "# #assumptions — Assumptions" && pass

run_test "proceed_keeps_the_mode"
OUT=$(invoke "#Code #proceed" | context_of)
assert_contains "$OUT" "# #=code — Code" && \
  assert_contains "$OUT" "# #proceed — Proceed" && pass

run_test "proceed_survives_second_turn"
invoke "#Code #proceed" >/dev/null
OUT=$(invoke "next step" | context_of)
assert_contains "$OUT" "HaltOnChoice" && pass

run_test "proceed_and_assumptions_share_record_format"
assert_eq "$(grep '^End of response' "$REPO_DIR/behaviors/assumptions/prompt.md")" \
  "$(grep '^End of response' "$REPO_DIR/behaviors/proceed/prompt.md")" && pass

run_test "tour_mode_injects_contract"
OUT=$(invoke "#=tour" | context_of)
assert_contains "$OUT" "# #=tour — Tour" && \
  assert_contains "$OUT" "MentalModel" && \
  assert_contains "$OUT" "{Mutation, NewCode, Recommendations, Fixes}" && \
  assert_contains "$OUT" "⊣ {#Record, #Frame, #Review}" && pass

run_test "tour_composite_injects_zoom"
OUT=$(invoke "#Tour" | context_of)
assert_contains "$OUT" "# #=tour — Tour" && \
  assert_contains "$OUT" "# #zoom — Zoom" && \
  assert_contains "$OUT" "# #epistemic — Epistemic" && pass

run_test "tour_contract_survives_second_turn"
invoke "#Tour" >/dev/null
OUT=$(invoke "zoom to Shape" | context_of)
assert_contains "$OUT" "MentalModel" && \
  assert_contains "$OUT" "ContentBelowLevel" && pass

run_test "zoom_injects_ladder_and_redirects"
OUT=$(invoke "#zoom" | context_of)
assert_contains "$OUT" "# #zoom — Zoom" && \
  assert_contains "$OUT" "ContentBelowLevel" && \
  assert_contains "$OUT" "invariants and what-it-never-does are Key points" && \
  assert_contains "$OUT" "the Deeper entry \"Evidence for <claim>\"" && \
  assert_contains "$OUT" "With #proceed: each level once for the whole region" && \
  assert_contains "$OUT" "never down into mechanism" && pass

run_test "delta_injects_contract_and_zoom_mapping"
OUT=$(invoke "#delta" | context_of)
assert_contains "$OUT" "# #delta — Delta" && \
  assert_contains "$OUT" "FileOrderWalkthrough" && \
  assert_contains "$OUT" "\"Mechanical: none\" when empty" && \
  assert_contains "$OUT" "NotChanged → Key points" && pass

run_test "tour_delta_keeps_the_mode"
OUT=$(invoke "#Tour #delta" | context_of)
assert_contains "$OUT" "# #=tour — Tour" && \
  assert_contains "$OUT" "# #zoom — Zoom" && \
  assert_contains "$OUT" "# #delta — Delta" && pass

run_test "route_catalog_lists_tour"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "#=tour — Build the user's mental model of existing code." && \
  assert_contains "$OUT" "#Tour → #=tour #zoom #epistemic #legible #concise" && \
  assert_contains "$OUT" "#zoom — Coarse to fine." && \
  assert_contains "$OUT" "#delta — Explain a change as the difference it makes." && pass

# === Subagents ===

echo ""
echo "Subagents:"

run_test "agent_token_gets_its_own_block"
OUT=$(invoke "#:a:challenge" | context_of)
assert_contains "$OUT" "<subagents>" && \
  assert_contains "$OUT" "<agent name=\"a\">" && \
  assert_contains "$OUT" "# #challenge — Challenge" && \
  assert_contains "$OUT" "<combine agents=\"a\">" && \
  assert_contains "$OUT" "# #all — All" && \
  assert_eq "${OUT%%<subagents>*}" "" && pass

run_test "repeat_and_comma_forms_are_equal"
A=$(invoke "#:a:challenge #:a:deep" | context_of)
reset_state
B=$(invoke "#:a:challenge,deep" | context_of)
assert_eq "$A" "$B" && assert_contains "$A" "# #deep — Deep" && pass

run_test "agent_tokens_never_enter_state"
invoke "#=design #concise" > /dev/null
BEFORE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
OUT=$(invoke "#:a:challenge #::a+b:diff" | context_of)
AFTER=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_eq "$AFTER" "$BEFORE" && \
  assert_contains "$OUT" "Active: #=design #concise." && \
  assert_contains "$OUT" "</subagents>" && pass

run_test "main_tags_and_agents_stay_isolated"
OUT=$(invoke "#Design #:a:challenge" | context_of)
AGENT=$(sed -n '/<agent name="a">/,/<\/agent>/p' <<< "$OUT")
assert_contains "$AGENT" "# #challenge — Challenge" && \
  assert_not_contains "$AGENT" "# #=design" && \
  assert_contains "$(cat "$TEST_HOME/.claude/behaviors-state/test-session")" "#=design" && \
  assert_not_contains "$(cat "$TEST_HOME/.claude/behaviors-state/test-session")" "#challenge" && pass

run_test "combinator_names_an_untagged_agent"
OUT=$(invoke "#:a:challenge #::a+b:diff" | context_of)
assert_contains "$OUT" "<agent name=\"b\">
</agent>" && assert_contains "$OUT" "<combine agents=\"a b\">" && pass

run_test "one_combine_group_per_prompt"
OUT=$(invoke "#:a:challenge #::a+b:diff #::b+a:deep #::c:all" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "# #deep — Deep" && \
  assert_not_contains "$OUT" "<agent name=\"c\">" && \
  assert_contains "$ERR" "Ignored #::c:all: agent c has no known behavior" && pass

run_test "tagged_agent_outside_group_is_on_call"
OUT=$(invoke "#:a:challenge #:b:steel-man #::a:diff" | context_of)
assert_contains "$OUT" "<subagents>"$'\n'"For this prompt only: spawn each agent below, except those inside <on-call>, as a subagent" && \
  assert_contains "$OUT" "<on-call>"$'\n'"You may also spawn the agents below as subagents, at your own judgement, for this prompt" && \
  assert_contains "$OUT" "<agent name=\"b\">" && \
  assert_contains "$OUT" "</on-call>"$'\n'"</subagents>" && \
  assert_contains "$(cat "$STDERR_FILE")" "On call: b" && pass

run_test "framework_excludes_nested_blocks"
OUT=$(invoke "#=code #:a:=frame" | context_of)
assert_contains "$OUT" "blocks inside <subagents> or <pipeline> are never part of it" && \
  assert_contains "$OUT" "For this prompt only: spawn each agent below" && pass

run_test "unknown_agent_tags_reported_with_agent_name"
invoke "#:a:nope #::a:zz" > /dev/null
assert_contains "$(cat "$STDERR_FILE")" "Unknown behaviors: a:#nope combine:#zz" && pass

run_test "url_and_glued_tokens_are_inert"
OUT=$(invoke "see https://x.com#:a:challenge and x#::a:diff" | context_of)
assert_empty "$OUT"

run_test "clear_with_agent_token_conflicts"
invoke "#CLEAR #:a:challenge" > /dev/null && RC=0 || RC=$?
assert_eq "$RC" "2" && assert_contains "$(cat "$STDERR_FILE")" "Conflict" && pass

run_test "explain_covers_agents_without_state"
OUT=$(invoke "#EXPLAIN #:a:challenge" | context_of)
assert_contains "$OUT" "<explain-subagents>" && \
  assert_contains "$OUT" "If an <explain-subagents> section is present" && \
  assert_not_contains "$OUT" "<explain-behaviors>" && pass

# === Pipelines ===

echo ""
echo "Pipelines:"

run_test "pipeline_token_renders_stages_in_order"
OUT=$(invoke "#>Test>Review>Code*2 fix it" | context_of)
assert_contains "$OUT" "<pipeline>" && \
  assert_contains "$OUT" "<stage n=\"1\" name=\"Test\">" && \
  assert_contains "$OUT" "<stage n=\"3\" name=\"Code\">" && \
  assert_contains "$OUT" "Stage 2 (Review) runs at most 2 times" && \
  assert_contains "$OUT" "If a stage carrying #triage reports a blocking finding" && \
  assert_eq "${OUT%%<pipeline>*}" "" && pass

run_test "pipeline_without_checker_counts_rounds"
OUT=$(invoke "#>Code>Test*" | context_of)
assert_contains "$OUT" "for at most 3 rounds" && \
  assert_contains "$OUT" "do not pause for the user" && \
  assert_not_contains "$OUT" "carrying #triage" && pass

run_test "pipeline_tokens_never_enter_state"
invoke "#=design #concise" > /dev/null
BEFORE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
OUT=$(invoke "#>Test>Review" | context_of)
AFTER=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
assert_eq "$AFTER" "$BEFORE" && \
  assert_contains "$OUT" "Active: #=design #concise." && \
  assert_contains "$OUT" "</pipeline>" && pass

run_test "pipeline_claims_agents_as_stages"
OUT=$(invoke "#:r1:Review,challenge #:r2:Review #:x:deep #::r1+r2:diff #::y+z:all #>Test>r1+r2" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_not_contains "$OUT" "spawn each agent below as a subagent" && \
  assert_contains "$OUT" "<combine agents=\"r1 r2\">" && \
  assert_contains "$OUT" "# #diff — Diff" && \
  assert_contains "$ERR" "On call: x" && \
  assert_contains "$ERR" "Ignored #::y+z:all: agents y, z have no known behavior" && \
  assert_not_contains "$ERR" "On call: #::y+z:all" && pass

run_test "one_pipeline_per_prompt"
OUT=$(invoke "#>Test>Review #>Code" | context_of)
assert_not_contains "$OUT" "name=\"Code\"" && \
  assert_contains "$(cat "$STDERR_FILE")" "Ignored #>Code: one pipeline per prompt" && pass

run_test "pipeline_with_unknown_stage_is_refused"
OUT=$(invoke "#:a:challenge #>Test>nope" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_eq "$OUT" "" && \
  assert_contains "$ERR" "Ignored #>Test>nope: stage 2 has no known behavior" && \
  assert_contains "$ERR" "Unknown behaviors: stage2:#nope" && pass

run_test "pipeline_with_untagged_group_member_names_it"
OUT=$(invoke "#:r1:challenge #>Test>r1+r2" | context_of)
assert_eq "$OUT" "" && \
  assert_contains "$(cat "$STDERR_FILE")" "Ignored #>Test>r1+r2: stage 2's agent r2 has no known behavior" && pass

run_test "pipeline_cap_out_of_range_is_refused"
OUT=$(invoke "#>Test*0" | context_of)
assert_eq "$OUT" "" && \
  assert_contains "$(cat "$STDERR_FILE")" "*N needs N from 1 to 999" && pass

run_test "framework_excludes_pipeline_blocks"
OUT=$(invoke "#=code #>Test" | context_of)
assert_contains "$OUT" "blocks inside <subagents> or <pipeline> are never part of it" && pass

run_test "clear_with_pipeline_token_conflicts"
invoke "#CLEAR #>Test>nope" > /dev/null && RC=0 || RC=$?
assert_eq "$RC" "2" && assert_contains "$(cat "$STDERR_FILE")" "Conflict" && pass

run_test "explain_covers_pipeline_without_state"
OUT=$(invoke "#EXPLAIN #>Test>Review*2" | context_of)
assert_contains "$OUT" "<explain-pipeline>" && \
  assert_contains "$OUT" "If an <explain-pipeline> section is present" && \
  assert_not_contains "$OUT" "<explain-behaviors>" && pass

# === Model tiers ===

TIERS_JSON="$TEST_HOME/.config/ai-behaviors/tiers.json"
write_tiers() { mkdir -p "$(dirname "$TIERS_JSON")"; printf '%s' "$1" > "$TIERS_JSON"; }
sync_tiers() { XDG_CONFIG_HOME="$TEST_HOME/.config" "$REPO_DIR/tiers-sync" --host claude-code > /dev/null; }

run_test "tiers_off_without_tiers_json"
rm -f "$TIERS_JSON"
OUT=$(invoke "#:a:Code #:b:Review" | context_of)
assert_not_contains "$OUT" "<spawn>" && pass

run_test "tiers_shipped_tier_file_picks_strong"
write_tiers '{"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"m-strong","cheap":"m-cheap"}}}'
OUT=$(invoke "#:a:Code #:b:challenge,@cheap #:c:deep" | context_of)
assert_contains "$OUT" "- a: subagent type aib-strong; report: a → strong → m-strong (from #=code)" && \
  assert_contains "$OUT" "- b: subagent type aib-cheap; report: b → cheap → m-cheap (from @cheap)" && \
  assert_contains "$OUT" "- c: general full-tool subagent, no model override; report: c → inherited (no tier)" && pass

run_test "tiers_spawn_section_outside_agent_blocks"
OUT=$(invoke "#:a:Code" | context_of)
BEFORE_AGENT="${OUT%%<agent name=\"a\">*}"
assert_contains "$BEFORE_AGENT" "</spawn>" && pass

run_test "tiers_stale_until_synced"
OUT=$(invoke "#:a:Code" | context_of)
assert_contains "$OUT" "Tier agents missing or out of date on claude-code: aib-strong." && \
  sync_tiers && \
  OUT=$(invoke "#:a:Code" | context_of) && \
  assert_not_contains "$OUT" "Tier agents missing" && \
  assert_eq "$(sed -n 2p "$TEST_HOME/.claude/agents/aib-strong.md")" "# generated by ai-behaviors ./tiers-sync from tiers.json; edits are overwritten" && pass

run_test "tiers_stale_when_model_changes_not_when_another_host_syncs"
write_tiers '{"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"m-strong","cheap":"m-cheap"},"opencode":{"strong":"x/y"}}}'
XDG_CONFIG_HOME="$TEST_HOME/.config" "$REPO_DIR/tiers-sync" --host opencode > /dev/null
OUT=$(invoke "#:a:Code" | context_of)
assert_eq "$(sed -n 's/^model: //p' "$TEST_HOME/.config/opencode/agents/aib-strong.md")" "x/y" && \
  assert_not_contains "$OUT" "Tier agents missing" && \
  write_tiers '{"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"m-other","cheap":"m-cheap"}}}' && \
  OUT=$(invoke "#:a:Code" | context_of) && \
  assert_contains "$OUT" "Tier agents missing or out of date on claude-code: aib-strong." && \
  sync_tiers && \
  write_tiers '{"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"m-strong","cheap":"m-cheap"}}}' && sync_tiers && pass

run_test "tiers_sync_check_snapshot_dates"
# ./tiers-sync --check against models.txt; prints its output, then "exit=N"
check_models() {
  local code=0
  XDG_CONFIG_HOME="$TEST_HOME/.config" TIERS_MODEL_LIST="$TEST_HOME/models.txt" "$REPO_DIR/tiers-sync" --check --host eca || code=$?
  echo "exit=$code"
}
write_tiers '{"tiers":["a","b","c","d"],"hosts":{"eca":{"a":"p/claude-opus-4-5","b":"p/claude-opus-4-5-20251001","c":"p/gpt-5-mini","d":"p/claude-opus-4-6"}}}'
printf '%s\n' p/claude-opus-4-5 p/claude-opus-4-5-20251101 p/claude-opus-4-5-20251001 p/gpt-5-mini p/gpt-6 p/claude-opus-4-6 > "$TEST_HOME/models.txt"
CHECK=$(check_models)
assert_contains "$CHECK" "eca a: p/claude-opus-4-5 is stale: p/claude-opus-4-6 is listed" && \
  assert_contains "$CHECK" "eca b: p/claude-opus-4-5-20251001 is stale: p/claude-opus-4-6 is listed" && \
  assert_contains "$CHECK" "eca c: p/gpt-5-mini (newest listed)" && \
  assert_contains "$CHECK" "eca d: p/claude-opus-4-6 (newest listed)" && \
  assert_contains "$CHECK" "exit=1" && \
  write_tiers '{"tiers":["a","b"],"hosts":{"eca":{"a":"p/claude-opus-4-6","b":"p/claude-opus-4-5-20251001"}}}' && \
  printf '%s\n' p/claude-opus-4-6 p/claude-opus-4-6-20260101 p/claude-opus-4-5-20251001 p/claude-opus-4-5-20251101 > "$TEST_HOME/models.txt" && \
  CHECK=$(check_models) && \
  assert_contains "$CHECK" "eca a: p/claude-opus-4-6 (newest listed)" && \
  assert_contains "$CHECK" "eca b: p/claude-opus-4-5-20251001 is stale: p/claude-opus-4-6 is listed" && \
  write_tiers '{"tiers":["b"],"hosts":{"eca":{"b":"p/claude-opus-4-5-20251001"}}}' && \
  printf '%s\n' p/claude-opus-4-5 p/claude-opus-4-5-20251001 p/claude-opus-4-5-20251101 > "$TEST_HOME/models.txt" && \
  CHECK=$(check_models) && \
  assert_contains "$CHECK" "eca b: p/claude-opus-4-5-20251001 is stale: p/claude-opus-4-5-20251101 is listed" && pass
write_tiers '{"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"m-strong","cheap":"m-cheap"}}}'

run_test "tiers_unusable_exact_model_falls_back_to_tier_file"
OUT=$(invoke "#:a:Code,@claude-opus-5-5" | context_of)
assert_contains "$OUT" "- a: subagent type aib-strong; report: a → strong → m-strong (from #=code; @claude-opus-5-5 is not a tier, and claude-code takes only sonnet, opus, haiku, fable)" && pass

run_test "tiers_stage_label_drops_model_refs"
OUT=$(invoke "#>Test,@cheap>Review*2" | context_of)
assert_contains "$OUT" '<stage n="1" name="Test">' && \
  assert_contains "$OUT" "Stage 2 (Review) runs at most 2 times" && pass

run_test "tiers_bad_tier_name_is_invalid_config"
write_tiers '{"tiers":["a b"],"hosts":{"claude-code":{"a b":"opus"}}}'
OUT=$(invoke "#:a:challenge,@opus" | context_of)
assert_contains "$(cat "$STDERR_FILE")" "not a valid tiers config" && \
  assert_not_contains "$OUT" "aib-" && pass
write_tiers '{"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"m-strong","cheap":"m-cheap"}}}'

run_test "tiers_warnings_on_stderr"
invoke "#:a:Code,@cheap,@strong #::a:diff,@x" > /dev/null
assert_contains "$(cat "$STDERR_FILE")" "a: @strong ignored; one @ per agent" && \
  assert_contains "$(cat "$STDERR_FILE")" "combine: @x ignored; the merge runs in the main agent" && pass

run_test "tiers_pipeline_stage_of_only_model_is_refused"
OUT=$(invoke "#>@strong>Code" | context_of)
assert_eq "$OUT" "" && \
  assert_contains "$(cat "$STDERR_FILE")" "stage 1 has no known behavior" && pass

run_test "tiers_bad_tiers_json_is_ignored_with_warning"
write_tiers 'nope'
OUT=$(invoke "#:a:Code,@opus" | context_of)
assert_contains "$(cat "$STDERR_FILE")" "not a valid tiers config" && \
  assert_not_contains "$OUT" "aib-" && pass
rm -f "$TIERS_JSON"

# === On call ===

run_test "pipeline_agent_no_stage_names_is_on_call"
OUT=$(invoke "#>Code>Review #:edges:boundary fix bill.py" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "</stage>"$'\n'"<on-call>"$'\n'"You may also spawn the agents below as subagents, at your own judgement, for as long as this pipeline runs" && \
  assert_contains "$OUT" "<agent name=\"edges\">"$'\n'"<behavior-modifiers>" && \
  assert_contains "$OUT" "</on-call>"$'\n'"</pipeline>" && \
  assert_not_contains "$OUT" "A <group> below is called whole" && \
  assert_eq "$ERR" "On call: edges" && pass

run_test "pipeline_unused_combinator_is_on_call_group"
OUT=$(invoke "#>Code>Test #:r1:Review,challenge #:r2:Review,steel-man #::r1+r2:diff" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "A <group> below is called whole" && \
  assert_contains "$OUT" "<group agents=\"r1 r2\">"$'\n'"<agent name=\"r1\">" && \
  assert_contains "$OUT" "</combine>"$'\n'"</group>"$'\n'"</on-call>" && \
  assert_not_contains "$OUT" "<stage n=\"3\"" && \
  assert_eq "$ERR" "On call: #::r1+r2:diff" && pass

run_test "second_combinator_is_on_call_group"
OUT=$(invoke "#:a:challenge #:b:steel-man #:c:deep #::a+b:diff #::b+c:all" | context_of)
assert_contains "$OUT" "<group agents=\"b c\">" && \
  assert_contains "$(cat "$STDERR_FILE")" "On call: #::b+c:all" && \
  assert_not_contains "$(cat "$STDERR_FILE")" "On call: c" && pass

run_test "on_call_agent_without_known_behavior_is_left_out"
OUT=$(invoke "#>Code #:x:nope" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_not_contains "$OUT" "<on-call>" && \
  assert_contains "$OUT" "</pipeline>" && \
  assert_contains "$ERR" "Ignored agent x: no known behavior" && \
  assert_contains "$ERR" "Unknown behaviors: x:#nope" && \
  assert_not_contains "$ERR" "On call" && pass

run_test "bad_tiers_json_is_warned_once_per_prompt"
write_tiers 'nope'
invoke "#>Code,@opus #:x:deep,@opus" > /dev/null
assert_eq "$(grep -c 'not a valid tiers config' "$STDERR_FILE")" "1" && pass
rm -f "$TIERS_JSON"

run_test "explain_names_on_call_and_prints_no_notice"
OUT=$(invoke "#EXPLAIN #>Code #:edges:boundary" | context_of)
assert_contains "$OUT" "If that section holds an <on-call> section" && \
  assert_not_contains "$(cat "$STDERR_FILE")" "On call" && pass

run_test "task_notification_prompt_is_left_alone"
reset_state
invoke "#Frame" > /dev/null
BEFORE=$(cat "$TEST_HOME/.claude/behaviors-state/test-session")
OUT=$(invoke "  <task-notification>
<result>Use #Refactor here.</result>
</task-notification>")
assert_empty "$OUT" && \
  assert_eq "$(cat "$TEST_HOME/.claude/behaviors-state/test-session")" "$BEFORE" && pass
reset_state

run_test "task_notification_after_leading_newlines_and_tabs_is_left_alone"
OUT=$(invoke $'\r\n\t <task-notification> #Refactor')
assert_empty "$OUT" && pass

run_test "task_notification_tag_elsewhere_is_a_normal_prompt"
OUT=$(invoke "see <task-notification> #Refactor" | context_of)
OUT2=$(invoke "<task-notification-x> #Refactor" | context_of)
assert_contains "$OUT" "# #=refactor" && \
  assert_contains "$OUT2" "# #=refactor" && pass
reset_state

# === Summary ===

echo ""
TOTAL=$((PASS + FAIL))
echo "$PASS/$TOTAL passed"
[ "$FAIL" -eq 0 ] && exit 0 || exit 1
