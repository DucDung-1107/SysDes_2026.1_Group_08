# MEDORA Use-Case Model Inventory

## Canonical actors

| Actor | Responsibility | Scope status |
| --- | --- | --- |
| Patient | Manages own appointment requests and released documents through a portal. | Phase 2 |
| Clinic Staff User (pre-authentication actor) | Represents an unauthenticated staff session before the system resolves the assigned internal role and facility scope. UC-001 applies to every staff actor. | MVP |
| Receptionist | Identifies/registers patients, manages appointments, check-in and queues. | MVP |
| Clinical Staff (abstract) | Shares the longitudinal-record and allergy/history access goals inherited by Nurse and Doctor. No broader administrative or prescribing permission is implied. | MVP modeling abstraction |
| Nurse | Records screening, vital signs and assigned care activities. | MVP |
| Doctor | Documents encounter, diagnosis, prescriptions, orders and closure. | MVP |
| Technician / Service Staff | Executes assigned services and records results. | MVP |
| Pharmacist / Medicine Staff | Records dispensing or administration when assigned. | MVP / optional by clinic workflow |
| Cashier | Creates invoices and records payment status. | MVP |
| Authorized Finance Staff | Requests and executes permitted refunds; approval follows the finance approval rule. | MVP |
| Authorized Registrar | Reviews flagged duplicates and performs approved record merges. A Receptionist may request a merge but cannot perform it. | MVP (decision D-1) |
| Clinic Manager | Supervises schedules, operations, dashboards and reports. | MVP |
| System Administrator | Manages accounts, roles, catalogs and configuration. | MVP |
| Auditor | Reviews approved audit evidence in read-only scope. | MVP |

## Use-case traceability

| ID range | Capability | Main FR source | Diagram source |
| --- | --- | --- | --- |
| UC-001 | Authenticate User | FR-001 | `overall-use-case-model.puml` |
| UC-010--UC-012, UC-018 | Patient search, registration and duplicate detection | FR-003, FR-004 | `patient-management.puml` |
| UC-010, UC-016--UC-017 | Requested and authorized patient-record merge | FR-003, FR-004, FR-031 | `patient-record-merge.puml` |
| UC-013--UC-014 | Clinical record and allergy/history access | FR-008, FR-018 | `patient-record-access.puml` |
| UC-015, UC-019 | Attachment management and patient audit review | FR-018, FR-030 | `patient-attachment-audit.puml` |
| UC-020--UC-026, UC-054 | Appointment planning and lifecycle; patient self-service view (Phase 2) | FR-005, FR-017, FR-024, FR-025 | `appointment-and-queue.puml`; `appointment-lifecycle.puml`; `patient-appointment-portal.puml` (Phase 2 only) |
| UC-027--UC-030 | Check-in and Queue Management | FR-006 | `check-in-and-queue.puml` |
| UC-031--UC-035 | Screening and Consultation | FR-007, FR-010 | `medical-examination.puml` |
| UC-036--UC-038, UC-041--UC-042 | Clinical Note Lifecycle and Encounter Closure | FR-009, FR-020, FR-021, FR-032 | `clinical-note-lifecycle.puml` |
| UC-039--UC-040, UC-056--UC-059 | Service Order, Resource Allocation, Execution, Result Review and Cancellation | FR-014, FR-015, FR-016, FR-017, FR-018 | `service-order-execution.puml` |
| UC-043--UC-045 | Prescription draft and medicine selection | FR-011, FR-012 | `prescription-preparation.puml` |
| UC-046--UC-048 | Safety check, reasoned override and prescription issue | FR-011, FR-012, FR-013 | `prescription-safety-issue.puml` |
| UC-049--UC-050 | Prescription print/export and post-issue amendment/cancellation | FR-012, FR-013 | `prescription-follow-up.puml` |
| UC-051--UC-052 | Medicine dispensing/administration and catalog management | FR-013, FR-028 | `medication-operations.puml` |
| UC-055 | View Released Documents (Phase 2) | FR-025, FR-029 | `patient-appointment-portal.puml` |
| UC-060--UC-064, UC-067--UC-069 | Billing and Payment | FR-022, FR-023, FR-027 | `billing-and-payment.puml` |
| UC-065--UC-066 | Refund Request and Approval | BR-009, FR-023 | `refund-lifecycle.puml` |
| UC-070--UC-074, UC-079 | Administration and Configuration | FR-002, FR-024, FR-028, FR-033 | `administration-and-governance.puml` |
| UC-075--UC-078 | Reporting and Audit | FR-026, FR-027, FR-030 | `report-and-audit.puml` |
| Overview | Grouped goals only | Cross-cutting overview; decomposed by the detailed diagrams above. | `overall-use-case-model.puml` |

Numbering note: UC-002--UC-009 and UC-053 are not allocated in the WorkStation brief or this inventory. They are identifier gaps, not approved but omitted actor goals; the requirements-to-use-case rows above define the intended coverage.

## Modelling decisions

- `<<include>>` denotes a mandatory reusable step, such as availability validation when booking and required-field validation before signing a note.
- `<<extend>>` denotes conditional behavior, such as overriding a medication-safety warning or applying an authorized discount.
- Patient self-service is labeled as a phase-2 assumption. No external clinical, payment, laboratory or imaging integration is depicted as implemented.
- The report's Section 3.4 provides detailed main, rejection and recovery flows for appointment booking, check-in, clinical-note signing/amendment, prescription issue, procedure scheduling/review/cancellation, payment/refund and related material cases. The remaining use cases are specified at the goal/relationship level in the focused diagrams and FR catalog.

## Business-rule inventory

| ID | Canonical rule | Principal entities | Section 3 linkage |
| --- | --- | --- | --- |
| BR-001 | Patient identity and duplicate control | Patient, MedicalRecord, AuditLog | FR-003, FR-004; UC-010--UC-018 |
| BR-002 | Availability before commitment | Appointment, ResourceBooking, Employee, ClinicService | FR-005, FR-015, FR-017; UC-021--UC-026 |
| BR-003 | Encounter and queue integrity | Encounter, Appointment | FR-006; UC-027--UC-030 |
| BR-004 | Least-privilege action control | UserAccount, Role, AuditLog | FR-002, FR-030; NFR-06, NFR-07 |
| BR-005 | Signed-note integrity | Encounter, ClinicalNote, AuditLog | FR-009; UC-037--UC-038 |
| BR-006 | Bounded clinical warnings | Prescription, PrescriptionItem, Medication | FR-011; UC-046--UC-048 |
| BR-007 | Order versus execution | ProcedureOrder, ResourceBooking, Encounter | FR-014, FR-018; UC-039--UC-040 |
| BR-008 | Prescription versus medicine event | Prescription, PrescriptionItem, MedicationAdministration | FR-012, FR-013; UC-043--UC-051 |
| BR-009 | Financial separation and history | Invoice, Payment, AuditLog | FR-022, FR-023; UC-060--UC-069 |
| BR-010 | Evidence of sensitive activity | AuditLog, UserAccount | FR-030; NFR-07; UC-077--UC-079 |

## Domain inventory

| Entity | Business definition | Established relationship/constraint |
| --- | --- | --- |
| Patient | Person receiving or seeking care. | Owns one conceptual longitudinal MedicalRecord and may have many Appointments and Encounters. |
| Appointment | Planned time allocation. | May lead to zero or one Encounter; cancellation/no-show does not create an Encounter. |
| Encounter | Actual clinical visit. | Belongs to one Patient and contextualizes clinical notes, diagnoses, prescriptions and procedure orders. |
| ClinicalNote | Structured consultation record. | Signed content is preserved; corrections are amendments rather than direct overwrite. |
| Prescription / PrescriptionItem | Clinical medicine order and its individual directions. | A prescription has one or more items; dispensing/administration remains separate. |
| ProcedureOrder | Request for a clinic service/procedure. | May require ResourceBooking and execution before a result is recorded. |
| Invoice / Payment | Charge record and financial transaction. | A payment settles or adjusts an invoice without editing clinical content. |
| UserAccount / Employee / Role | Account identity, staff member and access policy. | A role assignment does not itself grant unrestricted clinical-data access. |
| Attachment / AuditLog | Controlled document and accountability evidence. | Access is scoped; audit evidence retains sensitive activity without unnecessary duplication of clinical content. |

## Design decisions (22 October 2026)

The project owner delegated these decisions to the analyst on the basis of `paper.tex`. They are design decisions, not implemented behavior.

| ID | Decision | Basis in the report |
| --- | --- | --- |
| D-1 | The Authorized Registrar is a role. Only this role performs a record merge; a Receptionist may request one. | BR-001 and FR-004 (authorized merge evidence); TC-002 uses a registrar account and a receptionist account. |
| D-2 | Refund is its own entity and refers to one original Payment. An Encounter has at most one Invoice; an Invoice has many Payments. | BR-009 financial separation and history; Invoice--Payment row in the domain table; invoice created from eligible items at closure. |
| D-3 | The lifecycle states listed below are the canonical statuses. | Section 5 state machines; Appointment, Encounter, ClinicalNote, ProcedureOrder and Invoice distinctions in Section 2. |
| D-4 | A completed refund returns the Invoice to Partially Paid or Issued according to the net paid amount. A refund pending approval changes no invoice state. | BR-009 and the payment/refund SSD: a resulting balance is reported only after completion. |
| D-5 | A refund needing approval is approved by a Manager or an Authorized Finance Staff member who is not the requester. | Role tables and RBAC footnote b: approval is a separate step and pending approval is not a completed refund. |

## Status inventory

| Entity | States | Source figure |
| --- | --- | --- |
| Appointment | Draft, Booked, Confirmed, CheckedIn, NoShow, Canceled | `appointment-lifecycle.puml` |
| Encounter | Waiting, In Consultation, Awaiting Service, Awaiting Closure, Completed | `encounter-lifecycle.puml` |
| ClinicalNote version | Draft, Signed, Amendment Draft, Amended Signed Version | `clinical-note-version-lifecycle.puml` |
| ProcedureOrder | Created, Pending Allocation, Scheduled, Delayed, In Progress, Completed, Not Performed, Canceled | `procedure-order-lifecycle.puml` |
| Invoice | Draft, Issued, Partially Paid, Paid | `invoice-lifecycle.puml` |

Refund is modeled as its own accountable event and does not edit the original Payment.
