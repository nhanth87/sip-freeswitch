# Plan: nối Elisa + FreeSWITCH + HSS + EPC thành một hệ chạy được (Production P1)

## Hiện trạng (đã đọc code và pcap)
- **Data chưa qua SGW/PGW.** `UpfPfcpSbb` chỉ tạo danh sách lệnh GTP rồi cất vào `lastCommands`, không chỗ nào chạy. `sgwu`/`pgwu` là container `alpine sleep`; `ran-attach.pcap` không có gói GTP-U nào.
- **Core chưa điều khiển FreeSWITCH.** ESL mới dùng để theo dõi, cho nút admin và refresh sau REGISTER. Dialplan luôn là answer + phát tone.
- **SIP sang FS đã chạy, nhưng chỉ trong lab ghép tay.** `core-call6.pcap` có REGISTER, INVITE và RTP qua P/I/S-CSCF tới FS. UE ở đó là SIPp trên host, không đi qua EPC.
- **SIP còn thiếu:** CSCF không xử lý CANCEL, PRACK, UPDATE; 183 bị mất SDP. `external.xml` phụ thuộc STUN của Google.
- **Có hai HSS, hai DB thuê bao.** Khi Cx đứt, `CxClient` âm thầm chuyển sang HSS-lite nên lỗi bị che. Cx còn chặn thread SBB tới 3 s.
- **HLR mới có MAP SAI**, và `HssMain` chưa được đóng gói. Chưa có Rx từ P-CSCF, chưa có dedicated bearer.
- **UI chưa thấy EPC.** Không trang nào gọi tới HSS, SGW, PGW, PCRF hay UP. Thuê bao chỉ thêm được, chưa có tạm khóa, xóa, đổi SIM; nhiều thao tác chưa có nhật ký.
- **API quản trị EPC đang mở.** `PUT /epc/config` và `PUT /epc/pcrf/rules` không kiểm tra đăng nhập; ai vào được cổng 8099 cũng sửa được policy.

## Các bước (xong bước nào có pcap và phần UI của bước đó)
1. **Một stack, một bài test.** Tạo `docker-compose.p1.yml` và `tools/p1-e2e.sh`: attach → ping → REGISTER → gọi → BYE. Test đọc pcap từng chặng, thiếu chặng nào là fail. Ban đầu test sẽ đỏ.
2. **User plane thật.** Viết daemon C `epc-upd` (GTP-U :2152 + TUN), nhận PDR/FAR/QER/URR từ `UpfPfcpSbb` qua unix socket; SGW-U và PGW-U là hai container riêng. Đạt khi srsUE ping và iperf ra SGi, TEID khớp trên S1-U và S5-U, số byte khớp CDR.
3. **Một HSS/AuC duy nhất.** `epc-hss` giữ toàn bộ thuê bao; bỏ HSS-lite và fallback khỏi P1. S-CSCF lấy profile/iFC từ SAA. Cx và JDBC chạy bất đồng bộ, siết resync SQN, bắt buộc KEK riêng.
4. **HLR.** Đóng gói `HssMain`; thêm MAP UpdateLocation, InsertSubscriberData, CancelLocation, PurgeMS, dùng chung AuC và DB với HSS.
5. **SIP đúng chuẩn.** Thêm CANCEL/487, 183 kèm SDP, PRACK, UPDATE, re-INVITE, session timer ở cả ba CSCF và `ra-sip-servlet`.
6. **Core điều khiển FreeSWITCH.** Cuộc gọi vào FS được park; S-CSCF ra lệnh answer/play/bridge/kill qua `ra-freeswitch`. Cuộc A↔B neo media tại FS. FS chết thì cuộc gọi được giải phóng và ghi CDR.
7. **VoLTE qua EPC.** SIPp chạy trong netns của srsUE, P-CSCF lấy từ PCO. P-CSCF gửi Rx → PCRF → Gx RAR → Create Bearer QCI 1; BYE thì xóa bearer.
8. **UI điều khiển toàn bộ core.** EPC có API quản trị có xác thực; UI Elisa gọi qua API này, không đọc thẳng DB của EPC. Làm dần theo từng bước trên:
   - Topology: mọi node và mọi link (S6a, Cx, S11, S5, Sx, Gx, Rx, MAP, ESL) theo trạng thái peer thật, kèm cảnh báo.
   - Thuê bao: tạo, sửa, khóa, xóa, đổi SIM, APN/QoS, iFC trên một form, ghi vào `epc-hss`. Ki/OPc chỉ nhập, không hiện lại.
   - Phiên: xem và ngắt attach, PDN, bearer, đăng ký IMS, cuộc gọi; mỗi lệnh đi thành thủ tục thật (CLR, Delete Bearer, RTR, BYE).
   - Policy, APN, IP pool, CDR, lưu lượng, cấu hình node; mục nào cần restart thì ghi rõ. Điều khiển được từng FreeSWITCH, không chỉ một node.
   - Phân quyền ADMIN > GD > USER, nhật ký mọi thao tác, hỏi lại trước lệnh cắt dịch vụ.
9. **Độ bền.** Sửa lần attach đầu bị timeout (đo được 11,6 s, MME bỏ ở 7,5 s): chỉ báo ready khi các peer đã lên và đã warm-up. Kill thử từng node, bỏ mật khẩu mặc định, sau đó mới đưa lên k3s.

## Điều kiện đạt P1
- Mọi node core trong test là của project này; có placeholder, stub hoặc fallback trên đường test thì tính là fail. Báo cáo ghi từng chặng kèm mọi bug và lần retry.
- `p1-e2e.sh` xanh 10 lần liên tiếp từ lab khởi động nguội, pcap không có gói malformed.
- UI: lập danh sách mọi thao tác vận hành của core, mỗi dòng có test trình duyệt + pcap/DB chứng minh lệnh tới đúng node. Đủ 100% dòng mới đạt, không cần CLI hay SQL. Lệnh lỗi thì UI phải báo lỗi.
- 100 attach đạt 100%; 1.000 cuộc gọi đạt ≥ 99,5%; chạy liên tục 2 giờ không rò session hay bearer.
- Laptop này không chứng minh được 10k thuê bao hay 1–2 Gbit/s; phần đó cần server riêng, tôi sẽ không tuyên bố đạt.

## Đã chốt (owner, 2026-12-18)
- **User plane:** tự viết daemon C (`epc/upd`), giao thức qua unix socket; không dùng kernel `gtp`.
- **A↔B:** luôn đi qua FreeSWITCH.
- **Phạm vi:** P1 chỉ 4G; Gy/OCS và 5G để P2. MME dùng open5gs.
- **Client bên ngoài được phép:** srsUE/srsENB, MME/AMF của open5gs/free5gc, SIPp. Không thay node core nào.
- **Restart node từ UI:** chỉ qua k3s với quyền giới hạn; UI không điều khiển Docker.

## Lỗi tìm thêm khi đọc code (2026-12-18)
- F-TEID S1-U / S5-U mang địa chỉ của SGW-C / PGW-C (`SgwControl.localS1u`, `PgwControl.localS5`), không phải của user plane.
- SGW-C / PGW-C không đọc phản hồi PFCP, luôn báo GTP cause 16.
- `SxaRules` / `SxbRules` không tạo URR, nên không đo được lưu lượng.

## Trạng thái
Đang làm; chưa bước nào đạt. Kết quả từng bước ghi tại đây kèm pcap.
