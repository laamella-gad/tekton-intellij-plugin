---
name: intellij-plugin
description: Use when writing or reviewing IDE-side code in this plugin (src/main/kotlin/com/laamella/tekton/ide/**, plugin.xml, resources): Swing/graph painting, colors, fonts, actions, graph editor tab, dialogs and settings pages, inspections, quick fixes, background fetching, threading, disposables, extension registration, strings. Not needed for the PSI-free model/analysis packages.
---

# IntelliJ plugin rules for this project

Target: IntelliJ Platform 2025.1, IntelliJ Platform Gradle Plugin 2.x, Kotlin, JVM 21. The plugin never edits YAML: no completion, no suppress actions, no quick fixes that touch the file. The only quick fixes are settings-only ones (Add task source, Ignore ref): `startInWriteAction() = false`, an empty preview, and the dialog opened via `invokeLater`.

Distilled from Kilo's `jetbrains-ui`/`jetbrains-arch` skills and mdddj/idea-plugin-dev-skills, keeping only rules that apply here.

## Hard rules

- **UI technology:**
  - The graph is plain Swing, custom-painted (`GraphComponent`), shown in an editor tab (`TektonGraphEditorProvider`), not a tool window.
  - Dialogs and settings pages use Kotlin UI DSL v2 (`panel { row { cell(...) } }`).
  - No Compose/Jewel or JCEF.
- **UI DSL pitfalls:**
  - Radio buttons must sit inside `buttonsGroup { }`, even when passed in with `cell(radio)`; a Swing `ButtonGroup` is not enough. The DSL throws "Button group must be defined before using radio button" when the dialog opens.
  - The DSL checks such things only at build time, so every dialog and settings page needs a test that builds it (see Tests).
- **APIs:** no `@ApiStatus.Internal` APIs. Experimental APIs are allowed, but tell the user when you add one.
- **Threading:**
  - Swing creation, mutation, and reads happen on the EDT; annotate such methods with `@RequiresEdt` when not obvious.
  - PSI reads happen in a read action or under `CachedValuesManager`.
  - Never do index or PSI work on the EDT except through cached values that are cheap when warm.
  - Schedule EDT work with `invokeLater` plus an explicit `ModalityState`, or `ToolWindowManager.invokeLater` for tool-window work.
- **Lifetimes:**
  - Every listener and message-bus connection gets a parent `Disposable`: `messageBus.connect(disposable)`, `Disposer.register(parent, child)`.
  - Never use `Project` or `Application` as the parent of short-lived UI.
- **Network:**
  - Fetch only what a task source registered by the user serves. Never fetch a URL just because a YAML file names it. A fetch may go on to hosts the source depends on (GitHub raw files, registry token and storage hosts, redirects).
  - Fetch in `Task.Backgroundable`. A user-started check (the Test button) uses `runProcessWithProgressSynchronously`.
  - Offline mode disables all fetching.
  - HTTP goes through the `Http` interface, so tests swap in a fake. Live tests are opt-in (`TEKTON_LIVE=1`).
- **Extensions:**
  - Implementations are classes, never Kotlin `object`s.
  - They are stateless, and registered in `plugin.xml` under `defaultExtensionNs="com.intellij"`.
  - Light services use `@Service`; fetch them with `project.service<T>()` at the call site and do not cache them in fields.
- **Actions:**
  - An action that overrides `update()` must also override `getActionUpdateThread()`.
  - Use `BGT` when `update()` reads only the event's data context; use `EDT` only when it reads Swing component state. Reading an immutable value from a `@Volatile` field is fine on `BGT` (the graph toolbar does this; EDT there logged "8067 ms total to grab EDT").
  - Prefer `DumbAwareAction` and `DumbAwareToggleAction`; keep actions stateless apart from the captured panel.

## Look and feel

- **Components:** use `JBLabel`, `JBScrollPane`, `JBList`, `JBTable`, `Tree`, `JBSplitter`, `JBCheckBox` and `SimpleToolWindowPanel` instead of the raw Swing classes. Do not set Swing defaults explicitly (for example `isOpaque = false` on a component that is already non-opaque).
- **Sizes:** use `JBUI.scale(px)`, `JBUI.Borders.empty(...)` and `JBUI.insets(...)`; never raw `Insets`, `EmptyBorder`, or pixel `Dimension`. `GraphComponent` works in layout units and scales the `Graphics` by `JBUIScale.scale(1f) * zoom`, so fonts there are converted back to unscaled size (`unscaled(JBFont...)`).
- **Fonts:**
  - Use `JBFont.label()`, `small()`, `medium()`, `h1()`–`h4()` and `.asBold()`/`.asItalic()`.
  - Never `Font("...")`, and never `deriveFont(<literal size>)` or `deriveFont(Font.BOLD)` on a `JBFont`.
- **Colors:**
  - Every color comes from the theme.
  - Platform roles use `JBColor.namedColor("Label.foreground", fallback)`, `UIUtil.getLabelForeground()`, `NamedColorUtil.getInactiveTextColor()`, `JBColor.border()` and `JBUI.CurrentTheme.*`.
  - Diagram-specific colors live in `Colors` (`GraphComponent.kt`) as `JBColor.namedColor("TektonGraph.<name>", JBColor(light, dark))`, so themes can override them.
  - Use `JBColor.lazy {}` for colors that depend on the editor scheme.
  - Use `ColorUtil.withAlpha` for translucency.
  - No hex literals or `Color(...)` outside `Colors`; no `Gray.xNN`.
  - A color that is cached outside `JBColor` must be recomputed on a look-and-feel change (`updateUI()` or `LafManagerListener.TOPIC`).
- **HTML:** build it with `HtmlBuilder`/`HtmlChunk` and escape it with `StringUtil.escapeXmlEntities`; convert colors with `ColorUtil.toHtmlColor`.
- **Icons:** use `AllIcons.*` where possible. Custom SVG icons:
  - ship as `name.svg` plus `name_dark.svg` with the same geometry, 16×16 (or 20×20 for New UI tool-window stripes, `name@20x20.svg`);
  - use only New UI palette hex values (primary `#6C707E`/`#CED0D6`, blue `#3574F0`/`#548AF7`, red `#DB3B4B`/`#DB5C5C`, green `#208A3C`/`#57965C`, orange `#E66D17`/`#C77D55`);
  - put `fill="none"` on the root, with no CSS and no `currentColor`;
  - draw strokes 1px on `.5` coordinates;
  - load them with `IconLoader.getIcon("/icons/x.svg", javaClass)` into `@JvmField` fields.
- **Swing is retained-mode:** build a component once and mutate it (`update(model)`); do not rebuild it on every change. Call repaint or revalidate only on the component that changed, and only when something really changed.

## Strings

- User-visible strings belong in a `DynamicBundle` (`messages/TektonBundle.properties`). Annotate them `@Nls`, identifiers `@NonNls`, and user-data values shown verbatim `@NlsSafe`.
- Inspection display names come from `plugin.xml` (`displayName` or `key` plus `bundle`). Their descriptions live in `inspectionDescriptions/<ShortName>.html`.
- Status: most strings are still inline. Move them to the bundle when touching a file.

## Files that must change together

- **Structural rule (TKN-S) inspections** are one per `LintCategory`. A new or renamed S rule changes:
  - `Lint.categoryOf`;
  - the rule table in `docs/DESIGN.md`;
  - `LintTest`.
  - A new category adds a `LintCategory`, a `TektonInspection(category)` subclass, a `localInspection` entry (`shortName` = class name minus `Inspection`) and `inspectionDescriptions/<ShortName>.html`.
- **Best-practice rule (TKN-B)** gets its own inspection: a `TektonRuleInspection("TKN-Bxxx")` subclass, a `localInspection` entry under `groupPath="Tekton" groupName="Best practices"` with the default `level` and `enabledByDefault`, `inspectionDescriptions/<ShortName>.html`, the §7.2 table in `docs/DESIGN.md`, and `BestPracticesTest`, including the inspection count in `testOneInspectionPerRule`. These inspections highlight at the profile's level, so set the finding's `Severity` to the same default.
- **Rules that flag a team's deliberate choice** (root containers, parallel writers, params in internal scripts) default to a weak warning. Yellow is for things that are almost always wrong.
- **New extension or service:** registration in `plugin.xml`, plus the description bullets in `plugin.xml` when the change is user-visible.
- **Design decisions:** the decisions log in `docs/DESIGN.md`.

## Tests

- Tests use `BasePlatformTestCase` with inline YAML through `myFixture.configureByText`. Inspection tests use `myFixture.enableInspections(...)` plus `doHighlighting()`.
- Do not add production methods or `internal` accessors only for tests. Assert observable behaviour.
- Every `DialogWrapper` and settings page has a test that constructs it, in each mode it has (e.g. with and without the scope choice), then disposes it with `Disposer.dispose(dialog.disposable)`. This works headless and catches UI DSL build errors before a user sees them.
- When testing a fix for a reported bug, first make the test fail against the old code, e.g. with `git stash -- src/main`.
- Do not mock threading. Use no sleeps; wait deterministically.
- To run the real-repo stress test: `TEKTON_STRESS_DIR=<dir> ./gradlew test --tests '*StressTest*'`. Output goes to `build/stress/`.

## Build and run

- `./gradlew test`, `./gradlew buildPlugin`, `./gradlew runIde`.
- Run the Plugin Verifier against the installed IDE, not with `./gradlew verifyPlugin`: that downloads about 6 GB
  per IDE version. Do this before every release, and after changing which platform APIs are used. The second IDE
  is the 2025.1 that Gradle already unpacked, the oldest version we support:

  ```
  ./gradlew buildPlugin --offline
  java -jar ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.intellij.plugins/verifier-cli/*/*/verifier-cli-*-all.jar \
    check-plugin -offline -verification-reports-dir <scratchpad>/verify build/distributions/<plugin>.zip \
    ~/.local/share/JetBrains/Toolbox/apps/intellij-idea-community-edition \
    ~/.gradle/caches/*/transforms/*/transformed/ideaIC-2025.1
  ```

  It exits with 0 even when it finds problems, so read the output. Compatibility problems and internal API usages
  must be 0. Fix anything scheduled for removal when the replacement also exists in 2025.1.
- Quit the sandbox IDE with File → Exit. Pressing Stop on the Gradle run leaves orphaned JVMs.
- Never start two `runIde` runs at once.
- If the sandbox will not start, the IDE under `.intellijPlatform/ides/` may be incomplete: delete it and rerun.
