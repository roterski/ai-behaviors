# Model tiers for #: agents and #> stages, sourced by both hooks.
#
# A subagent's model comes from, in order: its @x (a tier name from tiers.json,
# else an exact model), the strongest `tier` file among its tags, tiers.json's
# "default", or nothing (the host's own choice). A tier reaches the host as a
# generated agent, aib-<tier>, written by ./tiers-sync with the host's model.
# Mirrors the "Model tiers" section of ai-behaviors.core.
#
# The sourcing hook sets TIERS_HOST (claude-code or eca) and defines
# resolve_dir. Per block: tiers_begin, then resolve_spawn per unit, then
# spawn_section.

TIERS_FILE="${XDG_CONFIG_HOME:-$HOME/.config}/ai-behaviors/tiers.json"
TIERS_CC_ALIASES="sonnet opus haiku fable"
SPAWN_INSTRUCTION="Spawn each one below as listed: a subagent type is one of your agent types; a model goes in your spawn call's model parameter. Never use a read-only agent type for these.
After spawning, write each one's report line: the text after \"report:\"."

TIERS_LOADED=""
TIERS_LIST=""     # tier names, one per line, strongest first
TIERS_DEFAULT=""
TIERS_MAP=""      # "tier<TAB>model" per line, for TIERS_HOST
TIERS_PROBLEM=""

# Read tiers.json once. Same validity test as valid-tiers-config? in core:
# an object whose "tiers" is a non-empty array of strings, "default" null or
# a string, "hosts" absent or an object. Anything else is ignored whole.
tiers_load() {
  [ -n "$TIERS_LOADED" ] && return 0
  TIERS_LOADED=1
  [ -f "$TIERS_FILE" ] || return 0
  local out kind a b
  out=$(jq -r --arg host "$TIERS_HOST" '
    if type == "object" and (.tiers | type) == "array" and (.tiers | length) > 0
       and all(.tiers[]; type == "string")
       and (.default == null or (.default | type) == "string")
       and (.hosts == null or (.hosts | type) == "object")
    then
      .tiers as $t
      | ($t[] | "tier\t" + .),
        (.default as $d | if ($d | type) == "string" and any($t[]; . == $d) then "default\t" + $d else empty end),
        ((.hosts // {})[$host] // {}
         | if type == "object"
           then to_entries[] | select((.value | type) == "string" and (.value | test("\\S"))) | "map\t" + .key + "\t" + .value
           else empty end)
    else "invalid" end' "$TIERS_FILE" 2>/dev/null) || out="invalid"
  if [ "$out" = "invalid" ]; then
    TIERS_PROBLEM="ignored $TIERS_FILE: not a valid tiers config"
    return 0
  fi
  while IFS=$'\t' read -r kind a b; do
    case "$kind" in
      tier) TIERS_LIST+="$a"$'\n' ;;
      default) TIERS_DEFAULT="$a" ;;
      map) TIERS_MAP+="$a"$'\t'"$b"$'\n' ;;
    esac
  done <<< "$out"
}

# Strength of tier $1: its first index in "tiers", 0 strongest; empty if none.
tier_index() { awk -v n="$1" '$0 == n { print NR - 1; exit }' <<< "$TIERS_LIST"; }

# The model TIERS_HOST maps tier $1 to; empty if none.
tier_model() { awk -F'\t' -v t="$1" '$1 == t { print $2; exit }' <<< "$TIERS_MAP"; }

# The tier behavior tag $1's `tier` file names, trimmed; empty if none.
behavior_tier() {
  local dir t
  dir=$(resolve_dir "${1#\#}")
  [ -n "$dir" ] && [ -f "$dir/tier" ] || return 0
  t=$(cat "$dir/tier")
  t="${t#"${t%%[![:space:]]*}"}"
  t="${t%"${t##*[![:space:]]}"}"
  printf '%s' "$t"
}

# Where ./tiers-sync writes TIERS_HOST's tier agents.
tiers_agent_dir() {
  case "$TIERS_HOST" in
    claude-code) echo "$HOME/.claude/agents" ;;
    eca) echo "$HOME/.config/eca/agents" ;;
    opencode) echo "${XDG_CONFIG_HOME:-$HOME/.config}/opencode/agents" ;;
  esac
}

# Start a block's <spawn> section.
tiers_begin() {
  SPAWN_LINES=""
  SPAWN_TIERED=""
  SPAWN_STALE=""
  SPAWN_WARNED=""
}

# Split a space-separated tag list $1 into SPLIT_TAGS (behaviors, deduped) and
# SPLIT_MODELS (the @x references, without "#@", deduped), both space-separated.
split_model_refs() {
  SPLIT_TAGS=$(tr ' ' '\n' <<< "$1" | grep '.' | grep -v '^#@' | awk '!seen[$0]++' | tr '\n' ' ' || true)
  SPLIT_MODELS=$(tr ' ' '\n' <<< "$1" | grep '^#@' | sed 's/^#@//' | awk '!seen[$0]++' | tr '\n' ' ' || true)
}

# Add unit $1's line to the <spawn> section. $2: the tags written for it,
# $3: their leaves, $4: its @x references (the first counts); all
# space-separated. Mirrors resolve-spawn in core.
resolve_spawn() {
  local unit="$1" typed="$2" leaves="$3" models="$4"
  local model_ref extra tag t idx best_idx="" best_tier="" best_tag="" tier="" source="" model="" line agent_file
  tiers_load
  read -r model_ref extra <<< "$models" || true
  if [ -n "$extra" ]; then
    echo "$unit: @$(sed 's/ *$//; s/ /, @/g' <<< "$extra") ignored; one @ per agent" >&2
  fi
  if [ -n "$TIERS_LIST" ]; then
    for tag in $(printf '%s\n' $typed $leaves | awk '!seen[$0]++'); do
      t=$(behavior_tier "$tag")
      [ -n "$t" ] || continue
      idx=$(tier_index "$t")
      if [ -z "$idx" ]; then
        echo "$tag: tier \"$t\" is not in tiers.json" >&2
        continue
      fi
      if [ -z "$best_idx" ] || [ "$idx" -lt "$best_idx" ]; then
        best_idx="$idx"; best_tier="$t"; best_tag="$tag"
      fi
    done
  fi
  if [ -n "$model_ref" ] && [ -n "$TIERS_LIST" ] && [ -n "$(tier_index "$model_ref")" ]; then
    tier="$model_ref"; source="@$model_ref"
  elif [ -n "$model_ref" ]; then
    :
  elif [ -n "$best_tier" ]; then
    tier="$best_tier"; source="$best_tag"
  elif [ -n "$TIERS_DEFAULT" ]; then
    tier="$TIERS_DEFAULT"; source="default"
  fi
  if [ -n "$model_ref$tier" ]; then
    SPAWN_TIERED=1
    if [ -n "$TIERS_PROBLEM" ] && [ -z "$SPAWN_WARNED" ]; then
      echo "$TIERS_PROBLEM" >&2
      SPAWN_WARNED=1
    fi
  fi
  [ -n "$tier" ] && model=$(tier_model "$tier")
  local inherit="- $unit: general full-tool subagent, no model override; report: $unit → inherited"
  if [ -n "$model" ]; then
    line="- $unit: subagent type aib-$tier; report: $unit → $tier → $model (from $source)"
    agent_file="$(tiers_agent_dir)/aib-$tier.md"
    if [ ! -f "$agent_file" ] || [ "$agent_file" -ot "$TIERS_FILE" ]; then
      [[ " $SPAWN_STALE " == *" aib-$tier "* ]] || SPAWN_STALE+=" aib-$tier"
    fi
  elif [ -n "$tier" ]; then
    line="$inherit (tier $tier from $source is not mapped for $TIERS_HOST)"
  elif [ -n "$model_ref" ] && [ "$TIERS_HOST" = "claude-code" ] && [[ " $TIERS_CC_ALIASES " == *" $model_ref "* ]]; then
    line="- $unit: general full-tool subagent with model $model_ref; report: $unit → $model_ref (from @$model_ref)"
  elif [ -n "$model_ref" ] && [ "$TIERS_HOST" = "claude-code" ]; then
    line="$inherit (@$model_ref is not a tier, and claude-code takes only $(sed 's/ /, /g' <<< "$TIERS_CC_ALIASES"))"
  elif [ -n "$model_ref" ]; then
    line="$inherit (@$model_ref is not a tier, and $TIERS_HOST can't set a model per spawn)"
  else
    line="$inherit (no tier)"
  fi
  SPAWN_LINES+="$line"$'\n'
}

# The <spawn> section, or nothing when no tier or @x applied to any unit.
spawn_section() {
  [ -n "$SPAWN_TIERED" ] || return 0
  printf '<spawn>\n%s\n%s' "$SPAWN_INSTRUCTION" "$SPAWN_LINES"
  if [ -n "$SPAWN_STALE" ]; then
    printf 'Tier agents missing or older than tiers.json on %s: %s. Tell the user to run ./tiers-sync in the ai-behaviors repo.\n' "$TIERS_HOST" "${SPAWN_STALE# }"
  fi
  printf '</spawn>'
}
