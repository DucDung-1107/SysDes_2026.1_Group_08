# Review Medora — trạng thái và lịch sử

P3/P4 đã hoàn tất theo checkpoint. Finding, quyết định và lý do đầy đủ được giữ trong JSON phase, verification và kho bridge riêng. Không gọi lượt timeout/ngắt là review thành công; sửa cuối sau reviewer do Codex test chưa được review thêm.

| Phạm vi | Task ID | Giới hạn và kết quả |
| --- | --- | --- |
| Kế hoạch/nền ban đầu | e1ebb394-c0d5-43cc-983d-e24ac0a32b99 | Architecture 3/3, implementation 2/2; Carbon báo payload bị cắt, chỉ coi là review một phần. |
| Batch P1/P2 | 874111db-91f6-46bb-92a0-e70dd16dd765 | Architecture 3/3, implementation 2/2; giữ lượt Carbon bị ngắt và follow-up được chủ dự án cho phép, không reset task. |
| P3 | 9b186c27-12af-41dc-9326-335567180774 | Architecture logical 3/3 (bridge 2), implementation 2/2; [review](review-p3.json), [verification](verification-p3.json). |
| P4 | ffab370b-cf47-4718-8d5f-046e7f64ea5f | Architecture 2/3, implementation 2/2; [review](review-p4.json), [verification](verification-p4.json). |

Recovery P1/P2 bắt buộc scope A/B đã xong; 21 quyết định và lỗi cache khi rút phân công điều dưỡng đã được xử lý. Các lượt kiểm tra thêm timeout được giữ, không tuyên bố Carbon phê duyệt toàn bộ source cuối của foundation. Xem verification recovery [A](verification-carbon-recovery-2026-12-08.json), [B](verification-carbon-recovery-b-2026-12-08.json), [read scope](verification-read-scope-2026-12-08.json), [P1/P2](verification-p1-p2.json) và [comparison lượt ngắt](carbon-interrupted-comparison.json). Ngoại lệ gọi thêm Carbon chỉ dành cho recovery P1/P2.

Kho riêng: `C:/Users/chanl/AppData/Local/AgentBridge/plans/medora-p3-p4-20261207/housekeeping-20261209`. Manifest file/byte/SHA và bản gốc REVIEW đầy đủ được ghi trong [cleanup](cleanup-2026-12-07.json). Sáu hồ sơ lịch sử đã chuyển nguyên byte khỏi src/docs/qa:

- carbon-recovery-focused.json
- carbon-recovery-scope-a-2.json
- carbon-recovery-scopes.json
- carbon-recovery-timeout-followup.json
- carbon-recovery.json
- cli-validation-2026-12-08.json

Các file source-material còn trong repo chỉ là chỉ mục trỏ bản lưu riêng có SHA; không dùng chúng làm payload source. Lượt dọn không gọi reviewer, không đổi counter và không tuyên bố reviewer đã duyệt việc bỏ test trùng.
