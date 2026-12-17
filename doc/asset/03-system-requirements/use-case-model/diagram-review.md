# MEDORA Use-Case Diagram Review Record

**Review scope:** overall model and all detailed use-case sources under `use-case-by-function`.

**Source of truth:** `[SYSDES_2026.1] WorkStation.md`, functional requirements FR-001 to FR-033.

## Corrections made before release

| Severity | Finding in the previous model | Correction |
| --- | --- | --- |
| Major | The overall model listed UC-001 in the inventory but did not depict authentication. | Added `UC-001 Authenticate User` and the abstract external actor `Clinic Staff User`; the inventory defines this actor as the pre-authentication staff role abstraction. |
| Major | Appointment booking showed availability validation, but rescheduling did not; check-in did not explicitly create the encounter and queue assignment. | Added mandatory `<<include>>` dependencies for both booking and rescheduling to availability validation, and from check-in to encounter/queue creation. |
| Major | The appointment and medical diagrams were too tall and dense for an A4 report figure. | Split appointment management from check-in/queue management, and clinical documentation from service-order execution. |
| Major | Audit filtering was modelled as mandatory whenever an audit log is reviewed. | Corrected it to `Filter Audit Events <<extend>> Review Audit Log`, because filtering is conditional. |
| Major | The medication-warning override extended the warning check rather than the valid prescription-issuance flow. | Corrected it to `Override Safety Warning with Reason <<extend>> Validate and Issue Prescription`; the safety check remains mandatory before issue. |
| Minor | Revenue reporting and price-list administration were linked to unrelated invoice-status/price-application behaviour. | Removed those misleading `<<include>>` dependencies. |
| Minor | Opening an encounter required reviewing history in the diagram, although this is a permitted action rather than a mandatory step for every role. | Removed the invalid mandatory dependency. |

## Review results

| Check | Result |
| --- | --- |
| Scope | Clinic-focused only. Patient self-service is explicitly labelled Phase 2. No hospital wards, external payment gateway, laboratory integration, or compliance claim is depicted. |
| Terminology and IDs | Use-case IDs and actor names are recorded in `model-inventory.md`; diagrams use the same identifiers. |
| UML semantics | Associations use undirected solid lines. Mandatory behavior uses `<<include>>`; conditional behavior uses `<<extend>>`. |
| Traceability | Each detailed diagram maps to WorkStation functional requirements in `model-inventory.md`. |
| Reference review | The two required references and the specific techniques adopted/not adopted are recorded in `reference-review.md`. |
| Rendering | The prior audit recorded 2x PlantUML renders; later source/layout edits invalidate a blanket pass. Current strict status is in the re-review below. |

## Remaining modelling boundary

The diagrams are requirement models, not implementation evidence. Any later claim that a capability is implemented, tested, or compliant must be supported by source code, test results, deployment evidence, or an approved policy.

## QA-driven edge review (17 December 2026)

The recommendations in `doc/asset/QA/Recommendation.xlsx` are primarily UI and UAT requirements. Failure conditions such as invalid input, 401/403, missing records, stale versions, resource conflicts, network/5xx errors, and recovery actions are not separate actor goals, so they remain in the detailed use-case exception flows and QA acceptance cases rather than being drawn as misleading `<<extend>>` use cases. The focused diagrams now annotate the material state-preserving boundaries for booking, check-in, note signing, prescription issue, procedure allocation/review, refunds, and report scope.

| Correction | Diagram change | QA / implementation trace |
| --- | --- | --- |
| Authentication edge was only described in a note. | Added an explicit `Clinic Staff User` association to UC-001 and a note making the common staff precondition clear. | QA 22; paper role/session and 401/403 behavior. |
| Procedure result review and doctor cancellation were described in the paper and code but absent from the diagram. | Added UC-058 Review Service Result or Non-performance and UC-059 Cancel Service Order with Reason; allocation now optionally extends order creation and includes availability validation. | QA 17-18; FR-017.1; procedure review and cancel commands. |
| Refund approval was modeled as mandatory for every refund. | UC-066 now conditionally extends UC-065 when policy requires independent approval; Finance and Manager can review, subject to requester separation. | QA 23; refund request/approval/execute policy and RBAC. |
| Key edge constraints and report audiences were not visible. | Split patient-portal, report/audit and refund lifecycles into focused figures; connected Phase-2 patients only to their own appointment requests, added report-read role links, optional clinical-history extension, and concise boundary notes on booking, check-in, clinical notes and medication issue. | QA 5-7, 12-18, 23, 51; paper permission matrix distinguishes report read from export. |

Use-case relationships represent mandatory reuse or conditional actor-visible behavior. Validation failure, denial, conflict and recovery remain exception flows; they are not labeled as `<<extend>>` merely because they are conditional outcomes.

### Strict re-review (17 December 2026)

The previous table's uniform 9/10 scores are withdrawn. They are not defensible: this review found a Phase-2 Patient actor attached to an MVP goal, an overbroad clinical-staff association with patient administration, and misleading prose beside the conceptual model. A successful PlantUML render proves syntax and output generation; it does not prove diagram quality.

The former crowded overview was replaced by two use-case overviews: a clinical workflow view and a finance/governance view. Role groups were removed; the figures use concrete actors and separate a doctor's service-order creation from technician execution, and refund execution from conditional manager approval. `Clinic Staff User` denotes the unauthenticated session before role/facility resolution and has no business goal beyond UC-001. The RBAC table and focused diagrams remain authoritative for detailed permissions.

| Diagram | Scope | UML | Flow | Consistency | Responsibility | Visual | Reader | Overall | Decision |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| Clinical workflow use-case overview | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 | Concrete role-to-goal edges; detailed exceptions remain in focused diagrams/specifications. |
| Finance and governance use-case overview | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 | Separates cashier, finance, manager, administrator and auditor goals; approval is conditional. |
| Patient identity, registration and merge views | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 | Split registration from controlled merge; duplicate detection and search edges remain explicit. |
| Clinical record, attachment and audit views | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 | Shared Nurse/Doctor access is shown through valid actor generalization; attachment and audit roles are separate. |
| Prescription and medicine-operation views | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 | Four focused diagrams separate preparation, safety/issue, follow-up and medicine events. |
| Patient identity domain view | 9 | 9 | 9 | 9 | 9 | 8 | 8 | 8.7 | Clear conceptual one-to-one view; only selected attributes are shown. |
| Patient and visit domain view | 9 | 9 | 8 | 8 | 9 | 6 | 7 | 8.0 | Distinguishes planned Appointment from Encounter; multiplicity labels at the Encounter end remain crowded. |
| Care and service domain view | 9 | 9 | 9 | 9 | 9 | 8 | 8 | 8.7 | Clear, selective responsibilities; allocation, event and audit detail remains in the ERDs and rules. |
| Settlement domain view | 9 | 9 | 9 | 9 | 9 | 8 | 8 | 8.7 | Clear immutable Payment/Refund relationship; invoice lines and refund-event fields remain in the physical model. |
| Appointment booking and lifecycle views | 9 | 9 | 9 | 9 | 9 | 8 | 8 | 8.7 | Splitting the eight goals improves page scale; phase-2 portal remains a separate proposal. |
| Prescription and medicine-operation views | 9 | 9 | 9 | 9 | 9 | 8 | 8 | 8.7 | Distinguishes prescription issue from dispensing; remains a goal model, not an execution contract. |
| Runtime path view (formerly captioned as interfaces) | 8 | 7 | 7 | 8 | 7 | 7 | 7 | 7.3 | Useful implemented path sketch; it does not specify formal provided/required interfaces or failure paths. |

The earlier table's scores are historical and superseded. The scores above are strict author-review scores for the newly reworked diagrams inspected in the current XeLaTeX PDF. The remaining detailed use-case figures were sampled rather than individually rescored, so this file does not certify every figure or the report as submission-ready. The patient/visit multiplicities remain close at report scale.

The current project PDF is `doc/report/paper.pdf` (134 pages), compiled with XeLaTeX in three passes. The default pdfLaTeX path still lacks `vnssbx10`. PlantUML render success and a PDF build establish syntax and embedding, not completeness of all actor-goal edges. The strict visual review remains sampled rather than a full figure-by-figure release certification.

