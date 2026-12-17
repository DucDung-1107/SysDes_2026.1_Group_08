# Section 3 Quality Review — System Requirements Analysis

**Updated:** 17 December 2026. This review now reflects the current implementation and expanded use-case figures; earlier statements that the repository had no code are superseded.

## Evidence and scope review

- **Requirements baseline:** `doc/report/[SYSDES_2026.1] WorkStation.md`.
- **Business baseline:** Section 1 and Section 2 of `doc/report/paper.tex`, including BR-001--BR-010 and the conceptual domain model.
- **UML baseline:** editable PlantUML sources and `model-inventory.md` under `doc/asset/03-system-requirements`.
- **Implementation evidence:** `src/` contains the application source and tests. The current report's implementation and test-evidence sections distinguish code inspection, test definitions and observed runs; this requirements review does not treat a diagram as proof of implementation.

## Diagram release checks

| Artifact group | Source count | Semantic parse | Render / visual review | Result |
| --- | ---: | --- | --- | --- |
| Functional decomposition | 1 | PlantUML parse passed. | Re-rendered at 2x PNG. Initial dependency arrows created crossings; they were removed because the artefact answers grouping, not architecture dependency. | Pass |
| Overall use-case overviews | 2 | PlantUML parse passed. | Re-rendered as clinical and finance/governance views with concrete roles and conditional refund approval; both inspected in the rebuilt report. | Pass for the reviewed views |
| Focused use-case diagrams | 19 | PlantUML parse passed for the changed sources. | Patient identity/access and four prescription views were re-rendered and inspected at report scale. Other unchanged figures remain sampled, not individually certified. | Mixed: reviewed figures improved; complete visual audit remains open |

## Consistency checks

- [x] Canonical actor names match the Section 2 role-to-activity map and `model-inventory.md`.
- [x] UC-001 and the 69 allocated focused UC IDs retain stable identifiers and map to FR sources; the inventory explains the unallocated numbering gaps.
- [x] Critical specifications cover trigger, preconditions, main success flow, alternatives, exceptions, authorisation, data changes, postconditions and business rules.
- [x] Specifications preserve the Appointment/Encounter, Prescription/MedicationAdministration, ProcedureOrder/Execution and Invoice/Payment distinctions established in Section 2.
- [x] The functional catalogue covers FR-001--FR-034 and the quality catalogue covers NFR-01--NFR-16 without asserting implementation.
- [x] RBAC applies least privilege and separates administrative, clinical and financial authority.
- [x] Traceability connects business rules, requirements, use cases, domain/design focus and planned verification.
- [x] New report figure paths resolve to rendered PNGs; the three recently split appointment/prescription figures were checked in the PDF at report scale.

## Unresolved decisions and missing evidence

1. Facility policies are needed for retention, consent, clinical-warning source/rules, record-merge approval, refund threshold, portal release and multi-branch scope.
2. FR-019, FR-024, FR-025, FR-033 and FR-034 are phased/configuration-dependent; they must not be presented as current external integrations.
3. NFR-01--NFR-03 and NFR-11 are proposed targets, not measured outcomes.
4. Requirements, API behavior and acceptance criteria are not all independently verified; use the current report's evidence matrix for the exact execution status.
5. The current deliverable `doc/report/paper.pdf` is 134 pages and succeeds with three XeLaTeX passes; the default pdfLaTeX route still lacks `vnssbx10`. Build logs retain underfull-box and infinite-glue-shrinkage warnings. Cross-references resolve, but warnings and sampled visual review remain limitations.

Section 3 remains a traceable requirements specification, but this review is not a blanket visual pass: the contact-sheet inspection found several diagrams that remain narrow at page scale. Implementation, test, deployment and compliance claims must be supported by their own evidence in the report and repository.
