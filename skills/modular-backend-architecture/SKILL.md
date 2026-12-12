---
name: modular-backend-architecture
description: Design isolated custom modules, stable contracts, adapters, and minimal Fleet integration boundaries.
---
# Modular Backend Architecture

Use when adding/extracting a feature or defining module and process boundaries.

1. Capture current behavior and all patch/API/database dependencies.
2. Define one owner module for each business capability.
3. Define stable domain types and contracts before cross-module integration.
4. Keep business logic inside its owning module.
5. Access Fleet through a narrow adapter or verified supported API.
6. Avoid direct Fleet-internal imports from custom domain modules.
7. Avoid direct writes to Fleet-owned tables.
8. Use explicit dependency injection at composition roots.
9. Keep module tests independent of Fleet internals where possible.
10. Choose process boundaries based on lifecycle, scaling, and fault isolation—not directory names.

**Architecture gate:** compare in-process registration through one small Fleet composition-root call with a separate Custom API process. Inspect actual source and write an ADR before choosing.

**Output:** module responsibility, interfaces, dependencies, data ownership, auth/error model, tests, and migration plan.
