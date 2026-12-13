# Tekton Pipelines: Viewer & Lint

An IntelliJ plugin that shows [Tekton](https://tekton.dev) Pipelines as a data-flow graph and reports
problems in Tekton YAML while you type.

The plugin never edits your YAML, and it never connects to a cluster.

This is a community plugin. It is not affiliated with or endorsed by the Tekton project, the
Continuous Delivery Foundation or JetBrains.

## Getting started

1. Install *Tekton Pipelines: Viewer & Lint* from *Settings | Plugins | Marketplace* and restart the IDE.
2. Open a YAML file with a Pipeline, PipelineRun or EventListener. The buttons at the top right of the
   editor switch between text, text and graph, and graph. The gutter icon next to `kind:` opens the
   graph in its own tab.
3. Problems show up in the editor. A Task that isn't in your project is reported as unresolved: press
   Alt+Enter on it to add the place it comes from (a *task source*), or to ignore it.

Task sources are listed in *Settings | Tools | Tekton Task Sources*. Every inspection can be turned off or
given another severity in *Settings | Editor | Inspections | Tekton*.

## Features

- **Pipeline graph.** A Pipeline or PipelineRun opens in a split editor (text, text and graph, or
  graph) and can open in its own tab. The graph shows tasks, run order, how params and results flow
  between tasks, `when` guards and workspaces. Click a port to trace a value; double-click jumps to
  the YAML.
- **EventListener view.** What each event starts: trigger groups, triggers, bindings, templates, the
  runs they create and the pipelines those run. Each trigger says what its interceptors check, which
  service account it creates runs as and which event fields its bindings read. Triggers, TriggerTemplates and
  (Cluster)TriggerBindings open the same view starting at themselves.
- **Where a Task is used.** A Task, ClusterTask or StepAction gets a "used by" gutter icon listing the
  pipeline tasks, TaskRuns and steps that use it.
- **Inspections.** Unresolved refs, param and workspace mismatches, pipeline structure that Tekton
  rejects, deprecated API, malformed `$(...)` references, and best practices (unpinned images,
  missing resource limits, root containers, duplicated trigger configuration, ...). Severities follow
  Tekton's own validation: what Tekton rejects is an error, the rest a warning at most, with a few
  [documented exceptions](docs/DESIGN.md#13-decisions-log).
- **Task sources.** Refs resolve from the project, local directories, git repositories (raw files over
  HTTPS), Artifact Hub, OCI bundles and URL prefixes (for `resolver: http`), with a cache and an
  offline mode.
- **Navigation.** Ctrl+Click on task refs, `runAfter` entries and `$(...)` references; a structure view
  for Tasks, Pipelines and PipelineRuns.

## Network access

The plugin fetches only what your task sources serve, never something just because a YAML file names its
URL. Without a remote source it makes no connections.

A fetch can also reach hosts the source depends on: `raw.githubusercontent.com` for a GitHub repository, the
login service and storage hosts of an OCI registry, and redirects. Git, hub and URL fetches are anonymous.
For an OCI registry the plugin uses the login stored in your Docker config file
(`~/.docker/config.json`), if there is one, and sends it only to log in to that registry.

## Known limits

- Kustomize overlays ([#7](https://github.com/laamella-gad/tekton-intellij-plugin/issues/7)) and Helm
  charts ([#8](https://github.com/laamella-gad/tekton-intellij-plugin/issues/8)) are not rendered.
- Git repositories and hubs must be public. Docker credential helpers are not supported.
- A `resolver: cluster` ref resolves only to a Task with the same name in a local directory source.

## Requirements

IntelliJ IDEA 2025.1 or later (or another JetBrains IDE with the bundled YAML plugin).

## Building

```
./gradlew buildPlugin    # plugin zip in build/distributions/
./gradlew test
./gradlew runIde         # a sandbox IDE with the plugin
```

Needs JDK 21. Install the zip with *Settings | Plugins | ⚙ | Install Plugin from Disk*.

## Design

[`docs/DESIGN.md`](docs/DESIGN.md) describes the model, the graph layout, every lint rule (with the
Tekton source each one follows) and the decisions made along the way.

## License

[Eclipse Public License 2.0](LICENSE).
