# Tekton plugin: project rules

## Tekton behaviour comes from Tekton's source

Every lint rule and all graph drawing logic must follow facts from Tekton's source code. Never guess or assume how Tekton behaves, not even when it seems obvious.

- **Sources** (local clones):
  - Pipelines: `~/IdeaProjects/tektoncd-pipeline`. Validation lives in `pkg/apis/pipeline/v1/*_validation.go`, run-time behaviour in `pkg/reconciler/`, variable handling in `pkg/substitution/`.
  - Triggers: the tektoncd/triggers repo. If it is not cloned locally, ask before using it.
- **Before writing or changing** a rule, or anything the graph draws (nodes, edges, titles, values, ordering), read the Tekton code that decides that behaviour. Do this every time.
- **Cite the source.** Name the file and line in the code comment or KDoc, in the commit message, or in the `docs/DESIGN.md` rule table.
- **Match Tekton's severity.** If Tekton rejects something, the rule is an error. If Tekton accepts it, the rule is at most a warning. Any deviation the user chose must be written down as a deviation (see the decisions log in `docs/DESIGN.md`).
- **If the source does not settle a question**, say so and ask. Don't fill the gap with a plausible guess. Examples are not facts either: files in `examples/` and the catalog can be invalid (e.g. `examples/**/no-ci/`).
- **When the user asks "is this how Tekton does it?"**, answer from the source with file:line references, not from memory.

See also `.claude/skills/intellij-plugin/SKILL.md` for IntelliJ platform rules.
