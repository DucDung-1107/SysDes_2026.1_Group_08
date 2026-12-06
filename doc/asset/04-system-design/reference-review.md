# Chapter 4 design review

The WorkStation brief supplies the release scope. The implementation views use the checked-in Compose file, Next.js configuration, Java packages, and Flyway migrations. The earlier Smart Hospital Management System and Software Ideas Modeler references informed the organization of the conceptual UML. The figures in this revision use MEDORA's own package and schema names.

## Figure checks

Scores use the order in the project playbook. The seven columns cover business scope, notation, completeness for the view, cross-artefact consistency, architecture fit, visual communication, and reader experience. These are author review scores for this chapter.

| Figure | Source and recheck | Corrections made | Scope | Notation | Completeness | Consistency | Fit | Visual | Reading | Mean |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 15 | Next.js rewrite and Spring controller, service, and persistence paths | Replaced legacy BCE role names and added the service and persistence boundaries | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 16 | Compose services, ports, network, mounts, and JDBC connection | Replaced the proposed topology and moved port labels into the relevant nodes | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 17 | V4 and V5 keys, optional appointment, and booking ownership | Added facility scope, actual identifier, queue, request key, and resource booking | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 18 | V4 documentation columns and successor rules | Corrected the signing actor and diagnosis key and added the note lineage | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 19 | V5 order, event, and prescription migrations | Added procedure result and event rows and reconciled the medication event item key | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 20 | V6 ledger keys and optional approval and completion fields | Removed the proposed payment status field and added the refund event relationship | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 21 | Patient and clinical controllers, services, and repositories | Replaced proposed registration and consultation controllers with Java types | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 22 | Billing service and shared persistence, replay, and audit types | Removed the proposed payment processor and showed the implemented dependencies | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 23 | V4 patient and visit relationships and the check-in path | Clarified walk-in optionality and separated multiplicity labels | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 24 | V6 financial references and the service-created invoice | Clarified invoice and event cardinalities and spaced multiplicity labels | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 25 | Java package names and representative imports | Showed the dependency from common to identity and separated adjacent dependency labels | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 26 | Next.js rewrite, API, database, and storage adapter | Replaced generic proposed components with implemented runtime interfaces | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |
| 27 | Security configuration, session validity filter, access guards, and security tests | Added the session and CSRF sequence with authentication, authorization, and use-case failures | 9 | 9 | 9 | 9 | 9 | 9 | 9 | 9.0 |

## Evidence limits

The final MiKTeX build resolves the bibliography and cross-references. The chapter occupies printed pages 59–79. All 21 chapter pages were rendered with Poppler and inspected after correcting the route formatting, transaction-table overlaps, and diagram labels.

The database figures select fields needed to explain the chapter's rules. The migrations provide the complete definitions. The package figure shows representative import dependencies. Database-level cross-package reads are captured in the package and transaction tables in the paper.

Existing test documentation supports the referenced security, workflow, and Compose scenarios. This documentation revision does not add application test results. Browser acceptance, externally hosted S3, production TLS, service-level measurements, and recovery exercises remain open.
