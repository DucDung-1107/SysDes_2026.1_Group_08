# Quy trình phát triển và bàn giao từng phase

Áp dụng cho các phase QA Medora khi người dùng yêu cầu tiếp tục triển khai. Codex là người quyết định và người duy nhất sửa project chính. Opus và Carbon là hai reviewer qua Antigravity, không được giao implementation. Chỉ chuẩn bị tài liệu/prompt không tự khởi động phase hoặc gọi model.

## Chuẩn bị mỗi phase

Phạm vi phải thỏa cả hai điều kiện: phục vụ web đang chạy (backend Java, frontend, migration, test, script, cấu hình, tài liệu kỹ thuật liên quan) và file hiện có thuộc phần Drax đã upload/duy trì. GitHub đã xác minh `drax1706` là Git author `NguyenKhacHoangPhuc`, có hai commit nền backend `68e56d6` và frontend `dd12a31`. Đọc `src/AGENTS.md`; kiểm tra lịch sử remote của từng file, không coi cả `src/` hoặc tác giả merge là quyền sửa. File của Trí/Quân/Dũng/người khác, kể cả bên trong `src/`, phải giữ nguyên; chưa rõ tác giả thì không sửa. Có thể tạo file riêng phục vụ web thay vì sửa tài liệu chung.

`AGENT.md` và `doc/`, `ref/`, `tools/`, `tmp/`, báo cáo ở gốc chỉ để tham khảo. Không viết báo cáo/vẽ sơ đồ, tạo thư mục phụ ở gốc hay project bên cạnh. Khi chủ dự án yêu cầu khôi phục, đối chiếu GitHub và đưa về đúng bản đã xuất bản, không sửa nội dung hoặc đè thay đổi local của người khác. Không coi quyền khôi phục là quyền chỉnh sửa phần đó về sau.

1. Đọc `HANDOFF.md`, các hướng dẫn áp dụng, source thật, QA gốc và gate trong `delivery-plan.json`. Kiểm tra Git root/branch/diff; không coi working tree hiện có là rác hoặc công việc của phiên mới.
2. Tách rõ yêu cầu, hành vi đang có, lỗi đã chứng minh, quyết định còn thiếu và tiêu chí chấp nhận. Giữ 51 hàng QA và các cặp trùng 38/40, 39/41. Không đồng nhất số test với số góp ý hoàn tất.
3. Đưa ra kế hoạch cụ thể: luồng nhân sự, API/DTO, quyền/phân công/cơ sở, trạng thái, transaction/version/idempotency, migration, UX lỗi, test và bằng chứng. Giải thích lợi ích trước khi thêm bảng/layer/interface/dependency.
4. Mỗi phase có task ID riêng vì phạm vi nghiệp vụ riêng. Nếu quá lớn cho payload bridge, xác định các phần nhỏ có acceptance độc lập **từ trước**, ghi rõ phần được review. Không chia lại cùng phạm vi hoặc tạo ID mới chỉ vì hết lượt/thất bại.

## Cả Opus và Carbon đều duyệt

| Bước | Người thực hiện | Kết quả cần lưu |
| --- | --- | --- |
| Kiến trúc lượt 1 | Opus qua `consult_antigravity` | Phản biện yêu cầu và phương án; task/conversation ID. |
| Kiến trúc lượt 2 | Carbon qua `continue_discussion`, đúng task/conversation | Phản biện phương án và các quyết định còn tranh luận. Đây là hội thoại có lịch sử, không gọi nó là một pass mù độc lập. |
| Chốt phương án | Codex | Chấp nhận/bác từng nhận xét với lý do và kiểm chứng. Lượt kiến trúc thứ 3 chỉ dùng cho bất đồng thực sự chưa giải quyết. |
| Triển khai và test | Codex | Thay đổi nhỏ, có hợp đồng rõ, test phù hợp và dữ liệu giả. |
| Review triển khai lượt 1 | Opus qua `review_code` | Bug, bảo mật, thiếu test, tính đúng nghiệp vụ và khả năng bảo trì. |
| Sửa và kiểm chứng | Codex | Tái hiện vấn đề, sửa lỗi được xác nhận, chạy lại test liên quan. |
| Review triển khai lượt 2 | Carbon qua `review_code`, cùng task, hội thoại mới | Pass độc lập về bảo mật/test/race/các giả định; nhận source sau sửa và đủ hợp đồng cần thiết. |
| Chốt phase | Codex | Xác minh Carbon, sửa lỗi xác nhận, test lại; cập nhật QA/evidence/handoff, rồi dọn artifact có kiểm soát. |

Tối đa 3 yêu cầu kiến trúc và 2 yêu cầu triển khai **mỗi task**, kể cả thất bại. Không tự retry, sửa counter, đổi phase hội thoại hoặc reset task để lách giới hạn. Sau pass cuối, lỗi mới được Codex sửa/test; ghi rõ phần sửa chưa được review thêm nếu hết lượt. Chỉ người dùng mới có thể cho phép follow-up bổ sung. Người dùng đã cho phép recovery Carbon P1/P2 thêm khi cần (“gọi bao nhiêu lượt cũng được”); mỗi follow-up vẫn phải liên kết lịch sử, khai báo scope/lượt trước dispatch, chẩn đoán lỗi và giữ hard cap của task. Không chạy loop mù hoặc suy rộng ngoại lệ này sang P3/P4.

Có thể code rồi review từng phần hoàn chỉnh giữa phase. Trong lúc một reviewer đang chạy, phải dừng **mọi sửa file, build/test và cleanup trong workspace được scan**. Không chạy hai model song song trên cùng workspace đang khóa. Không triển khai song song bằng agent khác; worktree chỉ dùng khi người dùng cho phép rõ.

## Chọn model, quyền và vận hành bridge

- Gọi `agent_status`; kiểm tra khả năng thật. Xác minh tên model đang có bằng giao diện/help/danh sách chính thức của `agy`, không khẳng định model là mạnh nhất chỉ từ tên.
- Tên đã dùng ở checkpoint: `Claude Opus 5.5 (High)` và `Gemini 4 Carbon (High)`. Đây là tên đã yêu cầu, không phải cam kết model còn khả dụng ở phiên sau. Nếu không có đúng model, báo hạn chế, không tự thay rồi ghi là đã dùng cả hai.
- MCP hiện không có tham số `model` trên các tool. Đọc README/source bridge để dùng session STDIO riêng với cấu hình model theo session và cùng state/task, giữ nguyên toàn bộ deny policy. Không thêm trường tool không tồn tại và không đổi config dùng chung giữa các lượt đang chạy. Adapter cũ ở TEMP chỉ là phương tiện tạm, không phải dependency bàn giao bền vững.
- Trước lượt mới, kiểm tra driver quản lý timeout/cancel và lưu bền vững run metadata, task ID, conversation ID ngay khi nhận init, trạng thái/exit và phản hồi. Lưu private ngoài repo; không ghi credential/env/PHI. Chụp tiến trình còn sống hoặc có conversation ID không phải bằng chứng review thành công. Nếu phải sửa bridge để đáp ứng việc này, sửa ở `C:/AI-Tools/agent-bridge`, test riêng; không nhét bridge vào Medora hoặc nới quyền.
- Mỗi yêu cầu giữ plan mode, strict + deny file/command/MCP/web; subprocess dùng argument array, không shell interpolation. Chỉ gửi proposal/source/diff được chọn trong manifest và giới hạn byte/file. Có đủ ngữ cảnh cho hai reviewer; ghi rõ phần bỏ sót/truncated.
- Không gửi `.env`, token, credential, dữ liệu người bệnh thật hoặc env dump. Được phép tiếp tục trong phạm vi người dùng đã ủy quyền; nếu automatic approval review chặn payload mới, nêu đúng lý do và xin duyệt manifest cụ thể, không đi vòng.
- Source thay đổi hoặc hậu kiểm lỗi: dừng, đọc incident và đối chiếu; không revert file người dùng hay tự clear incident. Khóa stale chỉ phục hồi bằng admin chính thức sau khi xác minh owner đã chết và record không đổi. Lượt bị ngắt vẫn tính; giữ trạng thái lịch sử và hạn chế kiểm chứng.
- `decision_only:true` không tốn lượt. Đặt **đầy đủ quyết định và lý do trong `decision`** hoặc chỉ dùng `message` khi không có `decision`; bridge lưu `decision ?? message`, không tự gộp hai trường.
- Reviewer không chạy được test qua deny policy. Carbon/Opus review test và đề xuất ca; Codex chạy test cục bộ và lưu kết quả thật. Không nói “Carbon đã chạy test” chỉ từ phản hồi nhận xét.

## Chuẩn kỹ thuật

Giữ Next.js/React, Spring Boot và PostgreSQL modular monolith. Luồng thật quyết định cấu trúc: vai trò, bản ghi, trạng thái, người phụ trách, thao tác kế tiếp, trường hợp bị chặn và cách phục hồi. Không thêm microservice/framework/layer chỉ vì một mẫu có sẵn trông chuyên nghiệp.

Code phải dễ đọc, dễ học và dễ mở rộng: tên rõ, hàm có trách nhiệm gắn kết, control flow tường minh, định dạng thông thường; comment ngắn cho quy tắc hoặc trade-off không hiển nhiên. Không nén một dòng để giảm số dòng. Tránh abstraction suy đoán nhưng giữ đủ validation, authorization, transaction và error handling.

Giữ UUID làm khóa nội bộ, mã/tên theo DTO đã phân quyền cho UI; không tạo cache danh tính toàn cục hoặc coi mã hiển thị là quyền. Bảo toàn session/context assertions, CSRF, assignment/facility guards, version và lịch sử lâm sàng/tài chính bất biến. Không sửa checksum migration cũ; thử nâng cấp/rollback an toàn trên DB riêng trước.

Test dựa trên rủi ro và kết quả quan sát: API/DB thật, đồng thời/idempotency khi liên quan, quyền chéo cơ sở/phân công, thao tác UI và recovery. Phân biệt fault injection với lỗi thật. Chỉ gọi hoàn tất khi có bằng chứng đúng gate; ảnh đẹp, test xanh ở phạm vi hẹp hoặc lời reviewer khen không chứng minh toàn hệ thống đạt.

## Dọn file sau mỗi phase

Thực hiện sau khi reviewer, test server, database tạm và writer liên quan đã dừng. Dọn theo nguồn gốc/nhu cầu, không theo tên hay tuổi file.

| Loại | Cách xử lý |
| --- | --- |
| Source, test, migration, config, package/lockfile, hướng dẫn | Giữ; không coi file chưa tracked là rác. |
| QA register/acceptance, verification, quyết định review, task/conversation ID, snapshot/integrity/comparison, ảnh được chọn + SHA | Giữ bằng chứng bền vững, cập nhật link. Không xóa lịch sử để làm đẹp trạng thái. |
| Script/adapter giúp tái hiện, khôi phục hoặc chạy phase sau | Giữ có README. Nếu ở TEMP, chuyển bản cần thiết sang chỗ private bền vững thuộc bridge trước khi dọn, hoặc lưu hướng dẫn tái tạo đã xác minh. Không copy bridge vào repo nhóm. |
| Log lỗi/trace/fixture còn cần điều tra | Giữ tối thiểu cần thiết trong private state, sanitize bản bàn giao. Trace/cookie/fixture runtime không commit. |
| Log lặp, report/browser artifact đã xuất đủ bằng chứng, fixture giả đã kết thúc, cache build của đúng lượt | Có thể xóa nếu xác minh do task tạo, không còn reader/writer và tái tạo được. Ghi lại trong cleanup record. |
| node_modules, Maven cache, Playwright browser binaries hoặc cache dùng chung | Giữ mặc định; không xóa mỗi phase gây cài lại hoặc mất khả năng tiếp tục. |
| `.git`, thay đổi người dùng, `.env`, secret, database/volume demo/chung, thư mục không rõ nguồn | Không đụng. `tmp`, `tools`, `texput.log` ở root không tự trở thành rác của phiên. |

Trước khi xóa: lập danh sách path tuyệt đối, nguồn gốc, mục đích, lý do bỏ/giữ và cách tái tạo. Chỉ xóa artifact đã được người dùng ủy quyền dọn và xác minh do công việc tạo ra. Cần xác nhận riêng cho dữ liệu không rõ nguồn, thay đổi phá hủy hoặc quyền nhạy cảm. Không `git clean -fdx`, reset hard hoặc `docker down -v`.

Trên Windows kiểm tra resolved path nằm trong đúng thư mục artifact của task, kể cả separator/reparse point; không xóa cả workspace/profile/TEMP chung. Dùng PowerShell native với `-LiteralPath`, không ghép đường dẫn sang shell khác. Giữ audit `src/docs/qa/cleanup-P<n>.json`: deleted/kept/reason/recreate/verification, không chứa secret. Kiểm tra diff và các link/evidence cần thiết vẫn còn; không chạy lại cả suite chỉ vì sửa tài liệu.

## Checkpoint bắt buộc

Cập nhật `HANDOFF.md`, trạng thái QA/phase và verification: phạm vi hoàn tất/chưa hoàn tất; branch/HEAD và dirty tree; file quan trọng; task/conversation/model và số lượt; từng finding/quyết định/lý do; lệnh/kết quả test đã chạy; bằng chứng; việc đã dọn/giữ; blockers và **bước tiếp theo cụ thể**. Khi bị ngắt, ghi checkpoint trước khi làm tiếp và không biến pending thành success.
