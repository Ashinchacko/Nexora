# Nexora development instructions

## Before making changes

- Read [NEXORA_CONTEXT.md](NEXORA_CONTEXT.md) completely, then read any more specific instructions for the affected area. Inspect only the relevant project structure and source. Reuse the documented architecture, feature status, mocks, and pending integrations; preserve working behavior and compatibility.
- Nexora is an offline Android demo. Keep simulated telemetry and operations separate from real host activity. Do not add server connections, collect credentials, execute host commands, touch real disks or server files, or deploy workloads as part of demo work. See the handoff for feature-specific contracts and backend boundaries.
- Maintain [NEXORA_CONTEXT.md](NEXORA_CONTEXT.md) for every change to Nexora, including follow-up fixes. Update it in the same change with the implementation and architecture, dependencies and permissions, data models and mock boundaries, pending integrations, known limitations, and actual build, test and device verification results. Replace superseded guidance and record anything still unverified before delivery.
- For visual changes, verify the current design reference and shared tokens described in the handoff before styling feature screens. Preserve saved appearance values, native launcher/widget routes, and accessibility behavior.

## Model and agent selection

Use the least expensive available model that can do the work reliably. Escalate only when the task warrants it or a lower tier cannot resolve it. Apply this to routing and delegation where supported; never claim a model switch or delegation that did not happen.

- **Lightweight:** file discovery, docs, text, icons/assets, styling and spacing, mock data, routine tests, boilerplate, repetitive edits and straightforward fixes.
- **Intermediate:** new screens and Compose components, ViewModels, repositories, navigation, state management, widgets, notifications, integration tests and moderate refactors.
- **Astra or another high-reasoning model:** complex architecture or refactoring, difficult debugging, cross-module dependencies, security and auth, RAID/destructive storage, complex concurrency and critical reviews. Don't use Astra by default.

Use AgentTeams for coordinated multi-step Nexora work when independent delegation is worthwhile. Stage the plan for approval unless explicitly asked to start immediately. Assign each member a narrow scope, relevant context and a concise deliverable. Run independent tasks in parallel; don't duplicate work or give agents overlapping write ownership. Handle tightly coupled or small tasks directly. If a delegated agent fails, an available replacement is authorized; disclose the replacement. The coordinator integrates changes, resolves conflicts, reviews the final diff and verifies the result.

## Implementation and verification

1. Identify affected components and contracts, assess complexity, and choose models and scopes. Delegate only where useful.
2. Implement the requested work rather than stopping at a plan. Prefer targeted edits, reuse existing components and dependencies, and avoid repeated full-file reads, unnecessary builds and overengineering. Do not trade safety, correctness or maintainability for speed.
3. Review the integrated changes, then build and test the affected functionality. For the Android debug build and JVM suite, run `./tools/nexora-build.sh :app:assembleDebug :app:testDebugUnitTest` from the workspace root. The wrapper serializes Gradle builds. Resolve discovered issues or report concrete blockers. Distinguish JVM/build results from device verification.
4. Check that the permanent handoff maintenance requirement above is satisfied before delivery.
5. Report what actually changed, models and subagents used if applicable, build/test results, remaining issues, and whether the handoff was updated.

## Collaboration

Every agent must follow [NEXORA_COLLABORATION.md](NEXORA_COLLABORATION.md), verify and publish file reservations before making changes, and maintain [NEXORA_CONTEXT.md](NEXORA_CONTEXT.md).
