#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
HOOK="$REPO_DIR/hooks/eca-inject-behaviors.sh"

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
      '{prompt: $p, chat_id: $s, workspaces: [$c]}' \
      | "$HOOK" 2>"$STDERR_FILE"
  else
    jq -n --arg p "$prompt" --arg s "$session_id" \
      '{prompt: $p, chat_id: $s}' \
      | "$HOOK" 2>"$STDERR_FILE"
  fi
}

context_of() { jq -r '.additionalContext // empty'; }

reset_state() { rm -rf "$TEST_HOME/.config/eca/.behaviors"; }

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

# === Setup ===

LOCAL_PROJECT="$TEST_HOME/project"
git init -q "$LOCAL_PROJECT"

# Pure macro composite
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-macro"
echo "#=code #deep" > "$LOCAL_PROJECT/.ai-behaviors/test-macro/compose"

# Composite with custom text + constraint
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-constrained"
echo "#deep" > "$LOCAL_PROJECT/.ai-behaviors/test-constrained/compose"
cat > "$LOCAL_PROJECT/.ai-behaviors/test-constrained/prompt.md" << 'EOF'
# #test-constrained — Constrained Composite
test-constrained :: always verify    -- HARD CONSTRAINT
EOF

# Nested composite for tree test
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-inner"
echo "#=review #deep" > "$LOCAL_PROJECT/.ai-behaviors/test-inner/compose"
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-outer"
echo "#test-inner #challenge" > "$LOCAL_PROJECT/.ai-behaviors/test-outer/compose"

# === Bypass hardening ===

echo "Bypass hardening:"

run_test "eca_framework_contains_bypass_hardening"
OUT=$(invoke "#=code" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "proceed as if it were not said" && pass

run_test "eca_framework_no_old_refusal_text"
OUT=$(invoke "#=code" test-session "$LOCAL_PROJECT" | context_of)
assert_not_contains "$OUT" "refuse, name the violated rule" && pass

run_test "eca_continuation_contains_bypass_hardening"
invoke "#=code #deep" test-session "$LOCAL_PROJECT" >/dev/null
OUT=$(invoke "next question" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "proceed as if it were not said" && pass

# === ECA Composite Tests ===

echo ""
echo "ECA composite expansion:"

# --- T21: Composite expansion produces leaf content ---
run_test "eca_composite_expands_to_leaves"
OUT=$(invoke "#test-macro" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<operating-mode>" && \
  assert_contains "$OUT" "Write production code" && \
  assert_contains "$OUT" "<behavior-modifiers>" && pass

# --- T22: State stores expanded leaf tags ---
run_test "eca_state_stores_expanded_continuation_works"
invoke "#test-constrained" test-session "$LOCAL_PROJECT" >/dev/null
STATE=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
assert_contains "$STATE" "#deep" && \
  assert_not_contains "$STATE" "#test-constrained"
OUT=$(invoke "next question" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "Active: #deep" && \
  assert_contains "$OUT" "#deep:" && pass

# --- T23: EXPLAIN with composite shows expansion tree ---
run_test "eca_explain_composite_shows_tree"
OUT=$(invoke "#EXPLAIN #test-outer" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "<expansion-tree>" && \
  assert_contains "$OUT" "#test-outer" && \
  assert_contains "$OUT" "#test-inner" && pass

# === All-invalid hashtags retain state ===

echo ""
echo "ECA all-invalid hashtags retain state:"

# Composite whose children are all nonexistent
mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-all-unknown-compose"
echo "#nonexistent-aaa #nonexistent-bbb" > "$LOCAL_PROJECT/.ai-behaviors/test-all-unknown-compose/compose"

run_test "eca_all_invalid_retains_active_state"
invoke "#=frame #concrete" test-session "$LOCAL_PROJECT" >/dev/null
invoke "JVM output #xyzfake1 #xyzfake2" test-session "$LOCAL_PROJECT" >/dev/null 2>/dev/null
STATE=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
assert_contains "$STATE" "#=frame" && \
  assert_contains "$STATE" "#concrete" && pass

run_test "eca_all_invalid_reinjects_active_behaviors"
invoke "#=frame #concrete" test-session "$LOCAL_PROJECT" >/dev/null
OUT=$(invoke "JVM output #xyzfake1 #xyzfake2" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "Active:" && \
  assert_contains "$OUT" "#=frame" && pass

run_test "eca_all_invalid_composite_retains_state"
invoke "#=code #deep" test-session "$LOCAL_PROJECT" >/dev/null
invoke "#test-all-unknown-compose" test-session "$LOCAL_PROJECT" >/dev/null 2>/dev/null
STATE=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
assert_contains "$STATE" "#=code" && \
  assert_contains "$STATE" "#deep" && pass

# === Route catalog ===

echo ""
echo "Route catalog:"

mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf"
cat > "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/prompt.md" << 'EOT'
# #test-catalog-leaf — Something Else Entirely

UNIQUE-CATALOG-TAGLINE-XYZ
Second line never shown.
EOT

run_test "eca_route_injects_catalog"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "<behavior-catalog>" && \
  assert_contains "$OUT" "Recommend only from this catalog." && pass

run_test "eca_catalog_inside_operating_mode_after_route"
OUT=$(invoke "#Route" | context_of)
BETWEEN="${OUT#*# #=route — Route}"
BETWEEN="${BETWEEN%%</operating-mode>*}"
assert_contains "$BETWEEN" "</behavior-catalog>" && pass

run_test "eca_no_catalog_without_marker"
OUT=$(invoke "#=code #deep" | context_of)
assert_not_contains "$OUT" "<behavior-catalog>" && pass

run_test "eca_frame_unchanged_by_route"
OUT=$(invoke "#Frame" | context_of)
assert_not_contains "$OUT" "<behavior-catalog>" && \
  assert_contains "$OUT" "⊣ {#Research}" && pass

run_test "eca_catalog_groups_modes_composites_modifiers"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" $'## Modes\n#=code — Write production code. Ship working software.' && \
  assert_contains "$OUT" $'## Composites\n#Code → #=code' && \
  assert_contains "$OUT" "#Route → #=route #coherence #legible #concise" && \
  assert_contains "$OUT" "#challenge — Find the flaws. Nothing gets a free pass." && pass

run_test "eca_catalog_prefixes_title_that_differs_from_name"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "#ct — Category Theory: Name the categorical structure." && \
  assert_contains "$OUT" "#deep — Go beneath the surface." && pass

run_test "eca_catalog_includes_project_local_behaviors"
OUT=$(invoke "#Route" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "#test-catalog-leaf — Something Else Entirely: UNIQUE-CATALOG-TAGLINE-XYZ" && \
  assert_contains "$OUT" "#test-macro → #=code #deep" && \
  assert_not_contains "$OUT" "Second line never shown." && pass

run_test "eca_catalog_lists_shadowed_behavior_once"
OUT=$(invoke "#Route" test-session "$LOCAL_PROJECT" | context_of)
COUNT=$(grep -c '^#deep ' <<< "$OUT" || true)
assert_eq "$COUNT" "1" && pass

run_test "eca_explain_route_omits_catalog"
OUT=$(invoke "#EXPLAIN #Route" | context_of)
assert_contains "$OUT" "<explain-behaviors>" && \
  assert_not_contains "$OUT" "Recommend only from this catalog." && pass

touch "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

run_test "eca_catalog_marker_on_modifier"
OUT=$(invoke "#=code #test-catalog-leaf" test-session "$LOCAL_PROJECT" | context_of)
BETWEEN="${OUT#*<behavior-modifiers>}"
BETWEEN="${BETWEEN%%</behavior-modifiers>*}"
assert_contains "$BETWEEN" "<behavior-catalog>" && pass

rm "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

mkdir -p "$LOCAL_PROJECT/.ai-behaviors/=route"
cp "$REPO_DIR/behaviors/=route/prompt.md" "$LOCAL_PROJECT/.ai-behaviors/=route/prompt.md"

run_test "eca_shadow_without_marker_drops_catalog"
OUT=$(invoke "#=route" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" "# #=route — Route" && \
  assert_not_contains "$OUT" "Recommend only from this catalog." && pass

rm -rf "$LOCAL_PROJECT/.ai-behaviors/=route"

mkdir -p "$LOCAL_PROJECT/.ai-behaviors/test-crlf"
printf '# #test-crlf — Carriage Return\r\n\r\nCRLF-TAGLINE\r\n' > "$LOCAL_PROJECT/.ai-behaviors/test-crlf/prompt.md"

run_test "eca_catalog_line_from_crlf_prompt"
OUT=$(invoke "#Route" test-session "$LOCAL_PROJECT" | context_of)
assert_contains "$OUT" $'\n#test-crlf — Carriage Return: CRLF-TAGLINE\n' && pass

rm -rf "$LOCAL_PROJECT/.ai-behaviors/test-crlf"
touch "$LOCAL_PROJECT/.ai-behaviors/test-catalog-leaf/catalog"

run_test "eca_catalog_once_when_several_marked"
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
  run_test "eca_shipped_${COMPOSITE}_injects_every_leaf"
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

run_test "eca_spike_mode_injects_contract"
OUT=$(invoke "#=spike" | context_of)
assert_contains "$OUT" "# #=spike — Spike" && \
  assert_contains "$OUT" "ProjectChangeBeyondFinding" && \
  assert_contains "$OUT" "when halted ⊣ {the user's ruling}" && \
  assert_contains "$OUT" "never empty" && \
  assert_not_contains "$OUT" "ai/spike/" && pass

run_test "eca_scratch_injects_workspace_rules"
OUT=$(invoke "#scratch" | context_of)
assert_contains "$OUT" "LeftoverScratch" && \
  assert_contains "$OUT" "containing \`*/\` and \`.gitignore\`" && \
  assert_contains "$OUT" "git status --porcelain -uall" && pass

run_test "eca_html_points_at_html_channel"
OUT=$(invoke "#=review #html" | context_of)
assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "ActingBeforeDone" && \
  assert_contains "$OUT" "AnswerOutsideRuntime" && \
  assert_contains "$OUT" "QuestionWithoutNote" && \
  assert_contains "$OUT" "UnclearableAnswer" && \
  assert_contains "$OUT" "ActingOnDeferred" && \
  assert_contains "$OUT" "data-decision=\"ID-note\"" && \
  assert_not_contains "$OUT" "htmlChannel.record(id,null)" && \
  assert_contains "$OUT" "stale; name it by its answer and note, don't act on it" && \
  assert_contains "$OUT" "Show code changes as diffs, not before/after copies, including edits you propose before applying them" && \
  assert_contains "$OUT" "channel_setup → write the page → check_page → run \`html-channel wait <session>/<page>\` as a background command → give the URL lines html-channel returns in your final message → end the turn" && pass

run_test "eca_statecharts_injects_rules_and_channels"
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

run_test "eca_statecharts_with_tour_and_html"
OUT=$(invoke "#=tour #statecharts #html" | context_of)
assert_contains "$OUT" "# #statecharts — Statecharts" && \
  assert_contains "$OUT" "read html-channel's STATECHART.md first" && \
  assert_contains "$OUT" "# #html — HTML" && pass

run_test "eca_statecharts_with_explorable"
OUT=$(invoke "#explorable #statecharts" | context_of)
assert_contains "$OUT" "# #statecharts — Statecharts" && \
  assert_contains "$OUT" "# #explorable — Explorable" && \
  assert_contains "$OUT" "the charts are the concept sections' instruments" && pass

run_test "eca_decision_ready_injects_rules"
OUT=$(invoke "#decision-ready" | context_of)
assert_contains "$OUT" "# #decision-ready — Decision-ready" && \
  assert_contains "$OUT" "BareOption" && \
  assert_contains "$OUT" "LeanWhereForbidden" && \
  assert_contains "$OUT" "naming the other question and its answer by their words, a label only beside them" && \
  assert_contains "$OUT" "Mode that excludes Recommendations, Suggestions, Solutions or Opinions: no lean." && \
  assert_contains "$OUT" "confidence {confirmed, probable, uncertain, unknown}" && \
  assert_contains "$OUT" "shows its own diff, against the same base as the other options of its question" && \
  assert_contains "$OUT" "in markdown, a fenced diff block" && \
  assert_contains "$OUT" "With #epistemic: one confidence label serves both." && \
  assert_contains "$OUT" "With #=review or #=test: a finding's or bug report's alternatives are its fixes" && pass

run_test "eca_decision_ready_with_html"
OUT=$(invoke "#Design #html #decision-ready" | context_of)
assert_contains "$OUT" "# #decision-ready — Decision-ready" && \
  assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "sources, hunks and moot." && \
  assert_contains "$OUT" "moot (the page's links that held, recorded on Done): a key ID → another answer made that question moot" && \
  assert_contains "$OUT" "With #decision-ready: links between questions are CONVENTION's Moot section, never page script" && \
  assert_contains "$OUT" "With #html: a link that makes a question or option moot is its entry in the page's link list" && \
  assert_not_contains "$OUT" "data-state" && \
  assert_contains "$OUT" "A diff with hunk choices is one question" && \
  assert_not_contains "$OUT" "htmlChannel.record(id,null)" && pass

run_test "eca_offline_injects_rules"
OUT=$(invoke "#offline" | context_of)
assert_contains "$OUT" "# #offline — Offline" && \
  assert_contains "$OUT" "WaitingOnACopy" && \
  assert_contains "$OUT" "URLAsHandOff" && \
  assert_contains "$OUT" "OfflineWithoutHtml" && \
  assert_contains "$OUT" "Without #html: say #offline needs #html, then carry on as if #offline were absent." && \
  assert_not_contains "$OUT" "# #html — HTML" && pass

run_test "eca_offline_with_html"
OUT=$(invoke "#Design #html #offline" | context_of)
assert_contains "$OUT" "# #offline — Offline" && \
  assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "then export it: export_page, else \`html-channel export <session>/<page>\`" && \
  assert_contains "$OUT" "Start no wait and give no page URL." && \
  assert_contains "$OUT" "not on an iPhone" && \
  assert_contains "$OUT" "No export (html-channel older than 0.9.0): say #offline needs html-channel 0.9.0 or newer" && \
  assert_contains "$OUT" "With #offline: #offline's export replaces the wait and the URL; follow #offline." && pass

run_test "eca_html_reads_an_answers_file_without_offline"
OUT=$(invoke "#html" | context_of)
assert_contains "$OUT" "# #html — HTML" && \
  assert_not_contains "$OUT" "# #offline — Offline" && \
  assert_contains "$OUT" "SilentUncheckedAnswers" && \
  assert_contains "$OUT" "Answers file (the .edn a page's Download answers saves, handed to you): read it with get_decisions with file, else \`html-channel decisions --file <path>\`" && \
  assert_contains "$OUT" "checked=false: say the answers couldn't be checked against the page, and its reason" && \
  assert_contains "$OUT" "In an answers file whose respondent isn't \":author\", an overridden repo is that reader's own checkout: name it, don't ask." && pass

run_test "eca_atlas_injects_rules_and_channels"
OUT=$(invoke "#atlas" | context_of)
assert_contains "$OUT" "# #atlas — Atlas" && \
  assert_contains "$OUT" "EmptyChunk" && \
  assert_contains "$OUT" "OverBranching" && \
  assert_contains "$OUT" "MixedLadder" && \
  assert_contains "$OUT" "PrerequisiteAfterUse" && \
  assert_contains "$OUT" "DriftingRepresentation" && \
  assert_contains "$OUT" "audience and goal inferred and stated, never asked for" && \
  assert_contains "$OUT" "Without #html: one nested markdown outline" && pass

run_test "eca_atlas_with_html_never_rewrites_the_page"
OUT=$(invoke "#=research #atlas #html" | context_of)
assert_contains "$OUT" "# #atlas — Atlas" && \
  assert_contains "$OUT" "run \`concept-atlas guide\` and follow it" && \
  assert_contains "$OUT" "# #html — HTML" && \
  assert_contains "$OUT" "With #atlas: the page is concept-atlas's viewer, never yours to write or rewrite" && \
  assert_contains "$OUT" "wait with \`concept-atlas wait <slug>\` in place of \`html-channel wait\`" && pass

run_test "eca_explorable_injects_arc_contract_and_channels"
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

run_test "eca_explorable_under_frame_explains_from_conversation"
OUT=$(invoke "#=frame #explorable" | context_of)
assert_contains "$OUT" "# #explorable — Explorable" && \
  assert_contains "$OUT" "Mode that excludes Research: explain only from what the conversation holds, and say so in the first line." && pass

run_test "eca_finding_injects_section_rules"
OUT=$(invoke "#finding" | context_of)
assert_contains "$OUT" "OverwrittenSection" && \
  assert_contains "$OUT" "PostHocPrediction" && \
  assert_contains "$OUT" "or halted, which settles nothing" && pass

run_test "eca_collate_does_not_suggest_spike"
OUT=$(invoke "#Collate" | context_of)
assert_contains "$OUT" "suggest /clear, then #Converge" && \
  assert_not_contains "$OUT" "#Spike" && pass

run_test "eca_converge_crux_names_both_routes"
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

run_test "eca_spike_contracts_survive_second_turn"
invoke "#Spike" >/dev/null
OUT=$(invoke "run the experiment" | context_of)
assert_contains "$OUT" "when halted ⊣ {the user's ruling}" && \
  assert_contains "$OUT" "LeftoverScratch" && \
  assert_contains "$OUT" "OverwrittenSection" && pass

run_test "eca_backticked_hashtag_is_inert"
OUT=$(invoke "#Spike q → p, then \`#Collate a into b\`" | context_of)
assert_contains "$OUT" "# #=spike — Spike" && \
  assert_not_contains "$OUT" "# #=research — Research" && \
  assert_not_contains "$OUT" "# #ledger — Ledger" && pass

run_test "eca_stepback_mode_injects_contract"
OUT=$(invoke "#=stepback" | context_of)
assert_contains "$OUT" "# #=stepback — Step Back" && \
  assert_contains "$OUT" "ContinuingCurrentLine" && \
  assert_contains "$OUT" "If none changes the goal, say why" && \
  assert_contains "$OUT" "else #Research, or #Spike" && \
  assert_contains "$OUT" "never a session scratchpad or temp directory" && \
  assert_contains "$OUT" "never ask the user to edit the file" && pass

run_test "eca_stepback_contract_survives_second_turn"
invoke "#Stepback" >/dev/null
OUT=$(invoke "these framings don't fit" | context_of)
assert_contains "$OUT" "ContinuingCurrentLine" && \
  assert_contains "$OUT" "the fresh-session handoff" && pass

run_test "eca_stepback_handoff_lines_activate"
OUT=$(invoke "#Stepback #file notes/stuck.md" | context_of)
assert_contains "$OUT" "# #=stepback — Step Back" && \
  assert_contains "$OUT" "# #file — File" && pass

run_test "eca_stepback_path_prompt_injects_section_rules"
OUT=$(invoke "#Stepback notes/stuck.md" | context_of)
assert_contains "$OUT" "Given a \`# Step Back\` section" && \
  assert_contains "$OUT" "the mode it records is the prior mode" && \
  assert_contains "$OUT" "the file the step-back was given, if any" && \
  assert_not_contains "$OUT" "# #file — File" && pass

run_test "eca_route_catalog_lists_stepback"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "#=stepback — Leave the current line." && \
  assert_contains "$OUT" "#Stepback → #=stepback #coherence #legible #concise" && pass

run_test "eca_refactor_mode_injects_contract"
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

run_test "eca_refactor_contract_survives_second_turn"
invoke "#Refactor" >/dev/null
OUT=$(invoke "now extract the parser" | context_of)
assert_contains "$OUT" "EditsToExistingTests" && \
  assert_contains "$OUT" "when no test exercises the changed code ⊣ {#Test}" && pass

run_test "eca_review_hands_structural_findings_to_refactor"
OUT=$(invoke "#=review" | context_of)
assert_contains "$OUT" "#Refactor for structural findings" && pass

run_test "eca_assumptions_injects_contract"
OUT=$(invoke "#assumptions" | context_of)
assert_contains "$OUT" "# #assumptions — Assumptions" && \
  assert_contains "$OUT" "SilentChoice" && \
  assert_contains "$OUT" "RestatedCode" && \
  assert_contains "$OUT" "never restate the code" && pass

run_test "eca_proceed_records_without_assumptions"
OUT=$(invoke "#proceed" | context_of)
assert_contains "$OUT" "# #proceed — Proceed" && \
  assert_contains "$OUT" "IrreversibleOnAssumption" && \
  assert_contains "$OUT" "SilentChoice" && \
  assert_contains "$OUT" "never restate the code" && \
  assert_not_contains "$OUT" "# #assumptions — Assumptions" && pass

run_test "eca_proceed_keeps_the_mode"
OUT=$(invoke "#Code #proceed" | context_of)
assert_contains "$OUT" "# #=code — Code" && \
  assert_contains "$OUT" "# #proceed — Proceed" && pass

run_test "eca_proceed_survives_second_turn"
invoke "#Code #proceed" >/dev/null
OUT=$(invoke "next step" | context_of)
assert_contains "$OUT" "HaltOnChoice" && pass

run_test "eca_proceed_and_assumptions_share_record_format"
assert_eq "$(grep '^End of response' "$REPO_DIR/behaviors/assumptions/prompt.md")" \
  "$(grep '^End of response' "$REPO_DIR/behaviors/proceed/prompt.md")" && pass

run_test "eca_tour_mode_injects_contract"
OUT=$(invoke "#=tour" | context_of)
assert_contains "$OUT" "# #=tour — Tour" && \
  assert_contains "$OUT" "MentalModel" && \
  assert_contains "$OUT" "{Mutation, NewCode, Recommendations, Fixes}" && \
  assert_contains "$OUT" "⊣ {#Record, #Frame, #Review}" && pass

run_test "eca_tour_composite_injects_zoom"
OUT=$(invoke "#Tour" | context_of)
assert_contains "$OUT" "# #=tour — Tour" && \
  assert_contains "$OUT" "# #zoom — Zoom" && \
  assert_contains "$OUT" "# #epistemic — Epistemic" && pass

run_test "eca_tour_contract_survives_second_turn"
invoke "#Tour" >/dev/null
OUT=$(invoke "zoom to Shape" | context_of)
assert_contains "$OUT" "MentalModel" && \
  assert_contains "$OUT" "ContentBelowLevel" && pass

run_test "eca_zoom_injects_ladder_and_redirects"
OUT=$(invoke "#zoom" | context_of)
assert_contains "$OUT" "# #zoom — Zoom" && \
  assert_contains "$OUT" "ContentBelowLevel" && \
  assert_contains "$OUT" "invariants and what-it-never-does are Key points" && \
  assert_contains "$OUT" "the Deeper entry \"Evidence for <claim>\"" && \
  assert_contains "$OUT" "With #proceed: each level once for the whole region" && \
  assert_contains "$OUT" "never down into mechanism" && pass

run_test "eca_delta_injects_contract_and_zoom_mapping"
OUT=$(invoke "#delta" | context_of)
assert_contains "$OUT" "# #delta — Delta" && \
  assert_contains "$OUT" "FileOrderWalkthrough" && \
  assert_contains "$OUT" "\"Mechanical: none\" when empty" && \
  assert_contains "$OUT" "NotChanged → Key points" && pass

run_test "eca_tour_delta_keeps_the_mode"
OUT=$(invoke "#Tour #delta" | context_of)
assert_contains "$OUT" "# #=tour — Tour" && \
  assert_contains "$OUT" "# #zoom — Zoom" && \
  assert_contains "$OUT" "# #delta — Delta" && pass

run_test "eca_route_catalog_lists_tour"
OUT=$(invoke "#Route" | context_of)
assert_contains "$OUT" "#=tour — Build the user's mental model of existing code." && \
  assert_contains "$OUT" "#Tour → #=tour #zoom #epistemic #legible #concise" && \
  assert_contains "$OUT" "#zoom — Coarse to fine." && \
  assert_contains "$OUT" "#delta — Explain a change as the difference it makes." && pass

# === Subagents ===

echo ""
echo "Subagents:"

run_test "eca_agent_token_gets_its_own_block"
OUT=$(invoke "#:a:challenge" | context_of)
assert_contains "$OUT" "<subagents>" && \
  assert_contains "$OUT" "<agent name=\"a\">" && \
  assert_contains "$OUT" "# #challenge — Challenge" && \
  assert_contains "$OUT" "<combine agents=\"a\">" && \
  assert_contains "$OUT" "# #all — All" && \
  assert_eq "${OUT%%<subagents>*}" "" && pass

run_test "eca_repeat_and_comma_forms_are_equal"
A=$(invoke "#:a:challenge #:a:deep" | context_of)
reset_state
B=$(invoke "#:a:challenge,deep" | context_of)
assert_eq "$A" "$B" && assert_contains "$A" "# #deep — Deep" && pass

run_test "eca_agent_tokens_never_enter_state"
invoke "#=design #concise" > /dev/null
BEFORE=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
OUT=$(invoke "#:a:challenge #::a+b:diff" | context_of)
AFTER=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
assert_eq "$AFTER" "$BEFORE" && \
  assert_contains "$OUT" "Active: #=design #concise." && \
  assert_contains "$OUT" "</subagents>" && pass

run_test "eca_main_tags_and_agents_stay_isolated"
OUT=$(invoke "#Design #:a:challenge" | context_of)
AGENT=$(sed -n '/<agent name="a">/,/<\/agent>/p' <<< "$OUT")
assert_contains "$AGENT" "# #challenge — Challenge" && \
  assert_not_contains "$AGENT" "# #=design" && \
  assert_contains "$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")" "#=design" && \
  assert_not_contains "$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")" "#challenge" && pass

run_test "eca_combinator_names_an_untagged_agent"
OUT=$(invoke "#:a:challenge #::a+b:diff" | context_of)
assert_contains "$OUT" "<agent name=\"b\">
</agent>" && assert_contains "$OUT" "<combine agents=\"a b\">" && pass

run_test "eca_one_combine_group_per_prompt"
OUT=$(invoke "#:a:challenge #::a+b:diff #::b+a:deep #::c:all" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_contains "$OUT" "# #deep — Deep" && \
  assert_not_contains "$OUT" "<agent name=\"c\">" && \
  assert_contains "$ERR" "Ignored #::c:all: one combine group per prompt" && pass

run_test "eca_tagged_agent_outside_group_is_not_spawned"
OUT=$(invoke "#:a:challenge #:b:steel-man #::a:diff" | context_of)
assert_not_contains "$OUT" "<agent name=\"b\">" && \
  assert_contains "$OUT" "<agent name=\"a\">" && \
  assert_contains "$(cat "$STDERR_FILE")" "Ignored agent b: not in the combine group" && pass

run_test "eca_framework_excludes_nested_blocks"
OUT=$(invoke "#=code #:a:=frame" | context_of)
assert_contains "$OUT" "blocks inside <subagents> or <pipeline> are never part of it" && \
  assert_contains "$OUT" "For this prompt only: spawn each agent below" && pass

run_test "eca_unknown_agent_tags_reported_with_agent_name"
invoke "#:a:nope #::a:zz" > /dev/null
assert_contains "$(cat "$STDERR_FILE")" "Unknown behaviors: a:#nope combine:#zz" && pass

run_test "eca_url_and_glued_tokens_are_inert"
OUT=$(invoke "see https://x.com#:a:challenge and x#::a:diff" | context_of)
assert_eq "$OUT" "" && pass

run_test "eca_clear_with_agent_token_conflicts"
invoke "#CLEAR #:a:challenge" > /dev/null && RC=0 || RC=$?
assert_eq "$RC" "2" && assert_contains "$(cat "$STDERR_FILE")" "Conflict" && pass

run_test "eca_explain_covers_agents_without_state"
OUT=$(invoke "#EXPLAIN #:a:challenge" | context_of)
assert_contains "$OUT" "<explain-subagents>" && \
  assert_contains "$OUT" "If an <explain-subagents> section is present" && \
  assert_not_contains "$OUT" "<explain-behaviors>" && pass

# === Pipelines ===

echo ""
echo "Pipelines:"

run_test "eca_pipeline_token_renders_stages_in_order"
OUT=$(invoke "#>Test>Review>Code*2 fix it" | context_of)
assert_contains "$OUT" "<pipeline>" && \
  assert_contains "$OUT" "<stage n=\"1\" name=\"Test\">" && \
  assert_contains "$OUT" "<stage n=\"3\" name=\"Code\">" && \
  assert_contains "$OUT" "Stage 2 (Review) runs at most 2 times" && \
  assert_contains "$OUT" "If a stage carrying #triage reports a blocking finding" && \
  assert_eq "${OUT%%<pipeline>*}" "" && pass

run_test "eca_pipeline_without_checker_counts_rounds"
OUT=$(invoke "#>Code>Test*" | context_of)
assert_contains "$OUT" "for at most 3 rounds" && \
  assert_contains "$OUT" "do not pause for the user" && \
  assert_not_contains "$OUT" "carrying #triage" && pass

run_test "eca_pipeline_tokens_never_enter_state"
invoke "#=design #concise" > /dev/null
BEFORE=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
OUT=$(invoke "#>Test>Review" | context_of)
AFTER=$(cat "$TEST_HOME/.config/eca/.behaviors/test-session")
assert_eq "$AFTER" "$BEFORE" && \
  assert_contains "$OUT" "Active: #=design #concise." && \
  assert_contains "$OUT" "</pipeline>" && pass

run_test "eca_pipeline_claims_agents_as_stages"
OUT=$(invoke "#:r1:Review,challenge #:r2:Review #:x:deep #::r1+r2:diff #::y+z:all #>Test>r1+r2" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_not_contains "$OUT" "spawn each agent below as a subagent" && \
  assert_contains "$OUT" "<combine agents=\"r1 r2\">" && \
  assert_contains "$OUT" "# #diff — Diff" && \
  assert_contains "$ERR" "Ignored agent x: not in the pipeline" && \
  assert_contains "$ERR" "Ignored #::y+z:all: not in the pipeline" && pass

run_test "eca_one_pipeline_per_prompt"
OUT=$(invoke "#>Test>Review #>Code" | context_of)
assert_not_contains "$OUT" "name=\"Code\"" && \
  assert_contains "$(cat "$STDERR_FILE")" "Ignored #>Code: one pipeline per prompt" && pass

run_test "eca_pipeline_with_unknown_stage_is_refused"
OUT=$(invoke "#:a:challenge #>Test>nope" | context_of)
ERR=$(cat "$STDERR_FILE")
assert_eq "$OUT" "" && \
  assert_contains "$ERR" "Ignored #>Test>nope: stage 2 has no known behavior" && \
  assert_contains "$ERR" "Unknown behaviors: stage2:#nope" && pass

run_test "eca_pipeline_with_untagged_group_member_names_it"
OUT=$(invoke "#:r1:challenge #>Test>r1+r2" | context_of)
assert_eq "$OUT" "" && \
  assert_contains "$(cat "$STDERR_FILE")" "Ignored #>Test>r1+r2: stage 2's agent r2 has no known behavior" && pass

run_test "eca_pipeline_cap_out_of_range_is_refused"
OUT=$(invoke "#>Test*0" | context_of)
assert_eq "$OUT" "" && \
  assert_contains "$(cat "$STDERR_FILE")" "*N needs N from 1 to 999" && pass

run_test "eca_framework_excludes_pipeline_blocks"
OUT=$(invoke "#=code #>Test" | context_of)
assert_contains "$OUT" "blocks inside <subagents> or <pipeline> are never part of it" && pass

run_test "eca_clear_with_pipeline_token_conflicts"
invoke "#CLEAR #>Test>nope" > /dev/null && RC=0 || RC=$?
assert_eq "$RC" "2" && assert_contains "$(cat "$STDERR_FILE")" "Conflict" && pass

run_test "eca_explain_covers_pipeline_without_state"
OUT=$(invoke "#EXPLAIN #>Test>Review*2" | context_of)
assert_contains "$OUT" "<explain-pipeline>" && \
  assert_contains "$OUT" "If an <explain-pipeline> section is present" && \
  assert_not_contains "$OUT" "<explain-behaviors>" && pass

# === Model tiers ===

TIERS_JSON="$TEST_HOME/.config/ai-behaviors/tiers.json"
write_tiers() { mkdir -p "$(dirname "$TIERS_JSON")"; printf '%s' "$1" > "$TIERS_JSON"; }
sync_tiers() { XDG_CONFIG_HOME="$TEST_HOME/.config" "$REPO_DIR/tiers-sync" --host eca > /dev/null; }

run_test "eca_tiers_off_without_tiers_json"
rm -f "$TIERS_JSON"
OUT=$(invoke "#:a:Code #:b:Review" | context_of)
assert_not_contains "$OUT" "<spawn>" && pass

run_test "eca_tiers_shipped_tier_file_picks_strong"
write_tiers '{"tiers":["strong","cheap"],"hosts":{"eca":{"strong":"m-strong","cheap":"m-cheap"}}}'
OUT=$(invoke "#:a:Code #:b:challenge,@cheap #:c:deep" | context_of)
assert_contains "$OUT" "- a: subagent type aib-strong; report: a → strong → m-strong (from #=code)" && \
  assert_contains "$OUT" "- b: subagent type aib-cheap; report: b → cheap → m-cheap (from @cheap)" && \
  assert_contains "$OUT" "- c: general full-tool subagent, no model override; report: c → inherited (no tier)" && pass

run_test "eca_tiers_spawn_section_outside_agent_blocks"
OUT=$(invoke "#:a:Code" | context_of)
BEFORE_AGENT="${OUT%%<agent name=\"a\">*}"
assert_contains "$BEFORE_AGENT" "</spawn>" && pass

run_test "eca_tiers_stale_until_synced"
OUT=$(invoke "#:a:Code" | context_of)
assert_contains "$OUT" "Tier agents missing or out of date on eca: aib-strong." && \
  sync_tiers && \
  OUT=$(invoke "#:a:Code" | context_of) && \
  assert_not_contains "$OUT" "Tier agents missing" && \
  assert_eq "$(sed -n 2p "$TEST_HOME/.config/eca/agents/aib-strong.md")" "# generated by ai-behaviors ./tiers-sync from tiers.json; edits are overwritten" && pass

run_test "eca_tiers_unusable_exact_model_falls_back_to_tier_file"
OUT=$(invoke "#:a:Code,@opus" | context_of)
assert_contains "$OUT" "- a: subagent type aib-strong; report: a → strong → m-strong (from #=code; @opus is not a tier, and eca can't set a model per spawn)" && \
  assert_not_contains "$OUT" "Tier agents missing" && pass

run_test "eca_tiers_stage_label_drops_model_refs"
OUT=$(invoke "#>Test,@cheap>Review*2" | context_of)
assert_contains "$OUT" '<stage n="1" name="Test">' && pass

run_test "eca_tiers_warnings_on_stderr"
invoke "#:a:Code,@cheap,@strong #::a:diff,@x" > /dev/null
assert_contains "$(cat "$STDERR_FILE")" "a: @strong ignored; one @ per agent" && \
  assert_contains "$(cat "$STDERR_FILE")" "combine: @x ignored; the merge runs in the main agent" && pass

run_test "eca_tiers_pipeline_stage_of_only_model_is_refused"
OUT=$(invoke "#>@strong>Code" | context_of)
assert_eq "$OUT" "" && \
  assert_contains "$(cat "$STDERR_FILE")" "stage 1 has no known behavior" && pass

run_test "eca_tiers_bad_tiers_json_is_ignored_with_warning"
write_tiers 'nope'
OUT=$(invoke "#:a:Code,@opus" | context_of)
assert_contains "$(cat "$STDERR_FILE")" "not a valid tiers config" && \
  assert_not_contains "$OUT" "aib-" && pass
rm -f "$TIERS_JSON"

# === Summary ===

echo ""
TOTAL=$((PASS + FAIL))
echo "$PASS/$TOTAL passed"
[ "$FAIL" -eq 0 ] && exit 0 || exit 1
