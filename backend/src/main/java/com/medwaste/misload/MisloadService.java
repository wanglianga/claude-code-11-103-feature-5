package com.medwaste.misload;

import com.medwaste.auth.AppUser;
import com.medwaste.common.ApiException;
import com.medwaste.common.Codes;
import com.medwaste.common.Db;
import com.medwaste.common.Jsonx;
import com.medwaste.common.Views;
import com.medwaste.custody.CustodyService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 错装归属核实与补救案件。
 *
 * 核心纪律（随题虚构）：
 * - 原 B 交接不删除，只标明被哪次更正引用；旧领取/处置权限停止新动作。
 * - A、B、承运方、处置厂分别保存各自证据，互不覆盖；封口证据可换版（旧版 SUPERSEDED 留痕）。
 * - 证据不足先冻结后续处置；不凭机构重量接近自动认领。
 * - A 的新委托只接管对应袋码；混箱无安全分离批准办法时保持待处理，不凭空拆箱。
 * - 两条补救路径：原封转运重交（两段运输）/ 厂内更正（不搬实物，四方确认口径不同）。
 * - 已入处置后发现错误只能事故与文书纠正，不能生成原封转运成功。
 */
@Service
public class MisloadService {
    private final Db db;
    private final CustodyService custody;

    /** 已终结、不再冻结实物的案件状态。 */
    public static final Set<String> TERMINAL = Set.of("CLOSED", "INCIDENT_DOCUMENTED", "CANCELLED");
    private static final Set<String> PARTIES = Set.of("HOSPITAL_A", "HOSPITAL_B", "TRANSPORTER", "PLANT");
    private static final List<String> PARTY_ORDER = List.of("HOSPITAL_A", "HOSPITAL_B", "TRANSPORTER", "PLANT");

    public MisloadService(Db db, CustodyService custody) {
        this.db = db;
        this.custody = custody;
    }

    // ============================ 查询 ============================

    public List<Map<String, Object>> list(String status) {
        String sql = """
                SELECT mc.*, oa.name AS claimed_org_name, ob.name AS listed_org_name,
                       ot.name AS transporter_org_name, op.name AS plant_org_name,
                       tp.name AS transfer_point_name
                FROM misload_cases mc
                JOIN orgs oa ON oa.id = mc.claimed_org_id
                JOIN orgs ob ON ob.id = mc.listed_org_id
                LEFT JOIN orgs ot ON ot.id = mc.transporter_org_id
                LEFT JOIN orgs op ON op.id = mc.plant_org_id
                LEFT JOIN transfer_points tp ON tp.id = mc.transfer_point_id
                {where}
                ORDER BY mc.id DESC
                """;
        List<Map<String, Object>> rows = "OPEN".equalsIgnoreCase(status)
                ? Views.list(db.list(sql.replace("{where}", "WHERE mc.status NOT IN ('CLOSED','INCIDENT_DOCUMENTED','CANCELLED')")))
                : Views.list(db.list(sql.replace("{where}", "")));
        rows.forEach(this::attachFlags);
        return rows;
    }

    public Map<String, Object> detail(String code) {
        Map<String, Object> mc = Views.of(db.one("""
                SELECT mc.*, oa.name AS claimed_org_name, ob.name AS listed_org_name,
                       oa.code AS claimed_org_code, ob.code AS listed_org_code,
                       ot.name AS transporter_org_name, op.name AS plant_org_name
                FROM misload_cases mc
                JOIN orgs oa ON oa.id = mc.claimed_org_id
                JOIN orgs ob ON ob.id = mc.listed_org_id
                LEFT JOIN orgs ot ON ot.id = mc.transporter_org_id
                LEFT JOIN orgs op ON op.id = mc.plant_org_id
                WHERE mc.code=?
                """, code));
        long id = ((Number) mc.get("id")).longValue();
        mc.put("evidences", Views.list(db.list(
                "SELECT * FROM misload_evidences WHERE case_id=? ORDER BY id", id)));
        mc.put("approvals", Views.list(db.list(
                "SELECT * FROM misload_approvals WHERE case_id=? ORDER BY id", id)));
        mc.put("actions", Views.list(db.list(
                "SELECT * FROM misload_actions WHERE case_id=? ORDER BY id", id)));
        mc.put("reissues", Views.list(db.list(
                "SELECT * FROM misload_mandate_reissues WHERE case_id=? ORDER BY id", id)));
        mc.put("rehandovers", Views.list(db.list(
                "SELECT * FROM misload_rehandovers WHERE case_id=? ORDER BY id", id)));
        mc.put("incidents", Views.list(db.list(
                "SELECT * FROM misload_incidents WHERE case_id=? ORDER BY id", id)));
        mc.put("transferPoints", Views.list(db.list(
                "SELECT * FROM transfer_points ORDER BY id")));
        mc.put("box", Views.of(db.maybeOne("""
                SELECT b.*, o.name AS custody_org_name FROM boxes b
                LEFT JOIN orgs o ON o.id=b.custody_org_id WHERE b.code=?
                """, mc.get("boxCode")).orElse(null)));
        attachFlags(mc);
        mc.put("eligibility", evaluateEligibility(mc));
        return mc;
    }

    public List<Map<String, Object>> listByManifest(long manifestId) {
        return Views.list(db.list(
                "SELECT * FROM misload_cases WHERE manifest_id=? ORDER BY id", manifestId));
    }

    public List<Map<String, Object>> transferPoints() {
        return Views.list(db.list("""
                SELECT tp.*, o.name AS designated_by_org_name,
                       (capacity_kg - used_kg) AS remaining_kg
                FROM transfer_points tp JOIN orgs o ON o.id=tp.designated_by_org_id
                ORDER BY tp.id
                """));
    }

    public List<Map<String, Object>> openForBox(String boxCode) {
        return Views.list(db.list("""
                SELECT * FROM misload_cases
                WHERE box_code=? AND status NOT IN ('CLOSED','INCIDENT_DOCUMENTED','CANCELLED')
                ORDER BY id
                """, boxCode));
    }

    private void attachFlags(Map<String, Object> mc) {
        @SuppressWarnings("unchecked")
        List<String> bags = (List<String>) mc.getOrDefault("bagSealCodes", List.of());
        mc.put("frozen", "MISLOAD_FROZEN".equals(boxStatus(mc.get("boxCode"))));
        mc.put("bagCount", bags.size());
    }

    private String boxStatus(Object boxCode) {
        if (boxCode == null) return null;
        return db.maybeOne("SELECT status FROM boxes WHERE code=?", boxCode)
                .map(r -> (String) r.get("status")).orElse(null);
    }

    // ============================ 建案与冻结 ============================

    @Transactional
    public Map<String, Object> create(String boxCode, String claimedOrgCode,
                                      String title, String description, AppUser user) {
        if (boxCode == null || boxCode.isBlank()) {
            throw ApiException.badRequest("BOX_REQUIRED", "必须指明发现错装的箱号");
        }
        boxCode = boxCode.trim().toUpperCase();
        Map<String, Object> box = db.one("SELECT * FROM boxes WHERE code=? FOR UPDATE", boxCode);
        if (!"PLANT".equals(box.get("custody_party"))) {
            throw ApiException.conflict("BOX_NOT_AT_PLANT",
                    "箱 " + boxCode + " 当前保管方为 " + box.get("custody_party") +
                            "；错装核实案件只受理处置厂未开包阶段发现的包件");
        }
        Map<String, Object> claimed = orgByCode(claimedOrgCode, "HOSPITAL");
        Long manifestId = box.get("active_manifest_id") == null ? null
                : ((Number) box.get("active_manifest_id")).longValue();
        if (manifestId == null) {
            throw ApiException.conflict("MANIFEST_REQUIRED", "箱 " + boxCode + " 没有关联交接单，无法核对原 B 联单归属");
        }
        Map<String, Object> manifest = db.one("SELECT * FROM manifests WHERE id=?", manifestId);
        long listedOrgId = ((Number) manifest.get("hospital_org_id")).longValue();
        long claimedOrgId = ((Number) claimed.get("id")).longValue();
        if (listedOrgId == claimedOrgId) {
            throw ApiException.badRequest("SAME_ORG_NO_MISLOAD",
                    "主张机构与联单登记机构相同，不构成错装；不能直接把机构编号改一下就当交接正确");
        }
        long transporterOrgId = ((Number) manifest.get("transporter_org_id")).longValue();
        long plantOrgId = user.orgId() == null ? ((Number) box.get("custody_org_id")).longValue() : user.orgId();

        // 当前轮次袋码：案件自始只覆盖这些袋
        Map<String, Object> round = db.one("""
                SELECT * FROM box_rounds WHERE id=(
                  SELECT id FROM box_rounds WHERE box_code=? ORDER BY round_no DESC LIMIT 1)
                """, boxCode);
        List<String> sealCodes = extractSealCodes(round.get("bags"));
        if (sealCodes.isEmpty()) {
            throw ApiException.badRequest("EMPTY_BOX_ROUND", "该箱轮次清单为空，无法按袋码核实归属");
        }

        // 两案同时认领同袋：非终结案件不得重叠（在应用层判重，避免 JSONB 操作符的数组绑定差异）
        List<Map<String, Object>> openCases = Views.list(db.list("""
                SELECT code, bag_seal_codes FROM misload_cases
                WHERE status NOT IN ('CLOSED','INCIDENT_DOCUMENTED','CANCELLED')
                """));
        String clashCode = null;
        for (Map<String, Object> c : openCases) {
            @SuppressWarnings("unchecked")
            List<String> existing = (List<String>) c.get("bagSealCodes");
            if (existing != null && existing.stream().anyMatch(sealCodes::contains)) {
                clashCode = (String) c.get("code");
                break;
            }
        }
        if (clashCode != null || !openForBox(boxCode).isEmpty()) {
            String other = clashCode != null ? clashCode
                    : (String) openForBox(boxCode).get(0).get("code");
            throw ApiException.conflict("MISLOAD_BAG_ALREADY_CLAIMED",
                    "袋码已被另一错装案件 " + other + " 认领；同一袋码不能由两案同时认领")
                    .with("existingCaseCode", other);
        }

        String code = Codes.next("ML");
        long id = db.insert("""
                INSERT INTO misload_cases
                  (code, status, box_code, box_round_id, manifest_id, manifest_code,
                   claimed_org_id, listed_org_id, transporter_org_id, plant_org_id,
                   bag_seal_codes, composition, title, description, created_by_name)
                VALUES
                  (?, 'OPEN', ?, ?, ?, ?,
                   ?, ?, ?, ?,
                   ?::jsonb, 'UNKNOWN', ?, ?, ?)
                """,
                code,                                              // code
                boxCode, round.get("id"), manifestId, manifest.get("code"), // box_code, round, manifest id, manifest code
                claimedOrgId, listedOrgId, transporterOrgId, plantOrgId,   // 四个机构
                Jsonx.write(sealCodes),                            // bag_seal_cases
                title == null || title.isBlank() ? "箱 " + boxCode + " 错挂联单归属核实" : title,
                description, user.displayName());                  // title, description, creator

        // 证据不足先冻结：冻结该包后续处置（不凭重量接近自动认领）
        freezeBox(boxCode, "MISLOAD_FROZEN");
        action(id, "CASE_OPENED", "处置厂未开包发现错装嫌疑并建案，包件即刻冻结；须四方分别补证后核实", user.displayName());
        custody.event("BOX", boxCode, "MISLOAD_FROZEN", "PLANT", "PLANT", plantOrgId,
                user.displayName(), "错装案件 " + code + " 建案冻结，暂停后续处置；原交接事实保留不删");
        return detail(code);
    }

    private void freezeBox(String boxCode, String status) {
        db.update("UPDATE boxes SET status=?, version=version+1 WHERE code=?", status, boxCode);
    }

    // ============================ 分方证据 ============================

    public record EvidenceReq(String ownerParty, String evidenceType, String title,
                              String fileRef, String contentNote, String supersedesCode) {}

    @Transactional
    public Map<String, Object> addEvidence(String caseCode, EvidenceReq req, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        String st = (String) mc.get("status");
        if (TERMINAL.contains(st) || Set.of("REHANDED", "CORRECTED").contains(st)) {
            throw ApiException.conflict("EVIDENCE_LOCKED",
                    "案件状态 " + st + "，补救已执行/终结，证据链锁定，不能再更换");
        }
        String party = resolveParty(req.ownerParty(), mc, user);
        if (req.evidenceType() == null || req.title() == null || req.title().isBlank()) {
            throw ApiException.badRequest("EVIDENCE_CONTENT_REQUIRED", "证据类型与标题必填");
        }
        Long supersedesId = null;
        if (req.supersedesCode() != null && !req.supersedesCode().isBlank()) {
            Map<String, Object> old = db.one("SELECT * FROM misload_evidences WHERE code=? AND case_id=?",
                    req.supersedesCode(), id);
            if (!party.equals(old.get("owner_party"))) {
                throw ApiException.forbidden("EVIDENCE_PARTY_MISMATCH",
                        "只能更换本方保存的证据，不能替换其他方材料");
            }
            supersedesId = ((Number) old.get("id")).longValue();
            db.update("UPDATE misload_evidences SET status='SUPERSEDED' WHERE id=?", supersedesId);
        }
        String evCode = Codes.next("EV");
        db.insert("""
                INSERT INTO misload_evidences(case_id,code,owner_party,owner_org_id,evidence_type,
                  title,file_ref,content_note,status,supersedes_id,submitted_by_name)
                VALUES (?,?,?,?,?,?,?,?,'SUBMITTED',?,?)
                """, id, evCode, party, partyOrgId(party, mc), req.evidenceType(), req.title(),
                req.fileRef(), req.contentNote(), supersedesId, user.displayName());
        action(id, "EVIDENCE_SUBMITTED",
                partyLabel(party) + "提交证据「" + req.title() + "」" +
                        (supersedesId != null ? "，并换版原封口/交接证据（旧版 SUPERSEDED 保留）" : ""),
                user.displayName());
        if ("OPEN".equals(st) || "FROZEN".equals(st)) {
            db.update("UPDATE misload_cases SET status='AWAITING_EVIDENCE' WHERE id=?", id);
        }
        return detail(caseCode);
    }

    // ============================ 核实 ============================

    public record BagVerdict(String sealCode, String actualOrgCode, Boolean sourceConfirmed,
                             Boolean conflict, String note) {}
    public record VerifyReq(Boolean sealIntact, List<BagVerdict> bags, String note) {}

    @Transactional
    public Map<String, Object> verify(String caseCode, VerifyReq req, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();

        // 四方证据缺一不可
        List<String> owners = db.list("SELECT DISTINCT owner_party AS p FROM misload_evidences WHERE case_id=? AND status='SUBMITTED'", id)
                .stream().map(r -> (String) r.get("p")).toList();
        List<String> missing = PARTY_ORDER.stream().filter(p -> !owners.contains(p)).toList();
        if (!missing.isEmpty()) {
            throw ApiException.conflict("EVIDENCE_INCOMPLETE",
                    "证据不足：仍缺 " + missing.stream().map(MisloadService::partyLabel).reduce((a, b) -> a + "、" + b).orElse("")
                            + " 的原交接/封口照片/来源材料；包件继续冻结")
                    .with("missingParties", missing);
        }
        boolean sealIntact = Boolean.TRUE.equals(req.sealIntact());

        @SuppressWarnings("unchecked")
        List<String> sealCodes = (List<String>) mc.get("bagSealCodes");
        List<Map<String, Object>> verdicts = new ArrayList<>();
        List<BagVerdict> input = req.bags() == null ? List.of() : req.bags();
        long claimedIdV = ((Number) mc.get("claimedOrgId")).longValue();
        String defaultActualOrg = orgCode(claimedIdV);
        for (String seal : sealCodes) {
            BagVerdict v = input.stream().filter(x -> seal.equals(x.sealCode())).findFirst().orElse(null);
            Map<String, Object> bag = db.one("SELECT * FROM bags WHERE seal_code=?", seal);
            String registeredOrgCode = bag.get("hospital_org_id") == null ? null
                    : (String) db.one("SELECT code FROM orgs WHERE id=?", bag.get("hospital_org_id")).get("code");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sealCode", seal);
            row.put("categoryCode", bag.get("category_code"));
            row.put("registeredOrgCode", registeredOrgCode);
            row.put("actualOrgCode", v != null && v.actualOrgCode() != null
                    ? v.actualOrgCode().trim().toUpperCase() : defaultActualOrg);
            row.put("sourceConfirmed", v == null || Boolean.TRUE.equals(v.sourceConfirmed()));
            row.put("conflict", v != null && Boolean.TRUE.equals(v.conflict()));
            row.put("note", v == null ? null : v.note());
            verdicts.add(row);
        }

        long claimedId = ((Number) mc.get("claimedOrgId")).longValue();
        long listedId = ((Number) mc.get("listedOrgId")).longValue();
        String claimedCode = (String) db.one("SELECT code FROM orgs WHERE id=?", claimedId).get("code");
        String listedCode = (String) db.one("SELECT code FROM orgs WHERE id=?", listedId).get("code");

        boolean anyConflict = verdicts.stream().anyMatch(r -> Boolean.TRUE.equals(r.get("conflict"))
                || Boolean.FALSE.equals(r.get("sourceConfirmed")));
        boolean allA = verdicts.stream().allMatch(r -> claimedCode.equals(r.get("actualOrgCode")));
        boolean hasA = verdicts.stream().anyMatch(r -> claimedCode.equals(r.get("actualOrgCode")));
        boolean hasB = verdicts.stream().anyMatch(r -> listedCode.equals(r.get("actualOrgCode")));
        String composition = anyConflict ? "CONFLICT" : allA ? "SINGLE_A" : (hasA && hasB ? "MIXED_A_B" : "UNKNOWN");
        boolean sufficient = sealIntact && !anyConflict && compositionMatches(composition);

        db.update("""
                UPDATE misload_cases SET seal_intact=?, evidence_sufficient=?, composition=?,
                  bag_org_map=?::jsonb, verification_note=?, verified_by_name=?, verified_at=now(),
                  status=?
                WHERE id=?
                """, sealIntact, sufficient, composition, Jsonx.write(verdicts),
                req.note(), user.displayName(), sufficient ? "VERIFIED" : "FROZEN", id);
        action(id, "VERIFICATION_DONE",
                "核实员确认实际袋码-机构关系：" + compositionLabel(composition) +
                        "；封口" + (sealIntact ? "完整" : "异常") + "；证据" + (sufficient ? "充分" : "不足，继续冻结"),
                user.displayName());
        if (!sufficient) {
            custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_VERIFY_FROZEN", "PLANT", "PLANT",
                    ((Number) mc.get("plantOrgId")).longValue(), user.displayName(),
                    "案件 " + caseCode + " 证据不足/封口异常/来源材料矛盾，保持冻结待补证");
        }
        return detail(caseCode);
    }

    private boolean compositionMatches(String c) {
        return "SINGLE_A".equals(c) || "MIXED_A_B".equals(c);
    }

    // ============================ 补救路径选择 ============================

    public record RemedyReq(String remedyType, String transferPointCode,
                            String currentMandateNote, String releasedScopeNote,
                            String plantCustodyNote, String transportHistoryNote) {}

    @Transactional
    public Map<String, Object> chooseRemedy(String caseCode, RemedyReq req, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        // 已入处置后发现错误：无论案件到哪一步，都只能事故与文书纠正
        if (disposed(mc)) {
            throw ApiException.conflict("MISLOAD_ALREADY_DISPOSED",
                    "包件已入处置，只能走事故与文书纠正，不能生成原封转运或厂内更正");
        }
        requireVerified(mc);
        String type = req.remedyType();
        if (!"TRANSFER_REHAND".equals(type) && !"ON_SITE_CORRECTION".equals(type)) {
            throw ApiException.badRequest("REMEDY_TYPE_INVALID",
                    "补救方式只能是 TRANSFER_REHAND（原封转运重交）或 ON_SITE_CORRECTION（厂内责任更正）");
        }
        Map<String, Object> eligibility = evaluateEligibility(mc);
        if (Boolean.FALSE.equals(eligibility.get("plantCategoryQualified"))) {
            throw ApiException.conflict("PLANT_QUALIFICATION_MISSING",
                    "本处置厂不具备该包件类别的有效服务资格，不能办理补救；" +
                            ("ON_SITE_CORRECTION".equals(type) ? "不具备处置资格的厂不得纳入现场更正" : "亦不得原封转出"))
                    .with("eligibility", eligibility);
        }
        Long pointId = null;
        String pointCode = null;
        if ("TRANSFER_REHAND".equals(type)) {
            if (req.transferPointCode() == null || req.transferPointCode().isBlank()) {
                throw ApiException.badRequest("TRANSFER_POINT_REQUIRED", "原封转运必须指定 A 的合格中转点");
            }
            Map<String, Object> tp = Views.of(db.one("SELECT * FROM transfer_points WHERE code=?",
                    req.transferPointCode().trim().toUpperCase()));
            pointId = ((Number) tp.get("id")).longValue();
            pointCode = (String) tp.get("code");
            assertPointEligible(tp, mc);
        }
        // 补救方式（重新）选择后，旧批准口径不再适用，清除旧批准并留痕，须重新四方签署
        Long oldApprovals = db.jdbc().queryForObject(
                "SELECT count(*) FROM misload_approvals WHERE case_id=? AND action='APPROVE'",
                Long.class, id);
        if (oldApprovals != null && oldApprovals > 0) {
            db.update("DELETE FROM misload_approvals WHERE case_id=? AND action='APPROVE'", id);
            action(id, "APPROVALS_RESET",
                    "补救方式重新选择为 " + type + "，原 " + oldApprovals + " 项批准口径失效，须四方重新批准",
                    user.displayName());
        }
        db.update("""
                UPDATE misload_cases SET remedy_type=?, transfer_point_id=?, transfer_point_code=?,
                  current_mandate_note=?, released_scope_note=?, plant_custody_note=?,
                  transport_history_note=?, status='APPROVAL_PENDING'
                WHERE id=?
                """, type, pointId, pointCode, req.currentMandateNote(), req.releasedScopeNote(),
                req.plantCustodyNote(), req.transportHistoryNote(), id);
        action(id, "REMEDY_CHOSEN", "ON_SITE_CORRECTION".equals(type)
                ? "选择厂内责任更正：不搬动实物，等待四方分别确认委托/解除范围/厂内保管/历史运送"
                : "选择原封转运重交至中转点 " + pointCode + "：后续单据对应明确物理移动，代价是两段运输与等待",
                user.displayName());
        return detail(caseCode);
    }

    /** 中转点资格：接收许可有效、类别适配、容量足够；不能转回普通科室或未经许可地点。 */
    private void assertPointEligible(Map<String, Object> tp, Map<String, Object> mc) {
        if (!"VALID".equals(tp.get("permitStatus"))) {
            throw ApiException.conflict("TRANSFER_POINT_PERMIT_INVALID",
                    "中转点 " + tp.get("code") + " 接收许可 " + tp.get("permitStatus") +
                            "；不能转回普通科室或未经许可地点");
        }
        @SuppressWarnings("unchecked")
        List<String> allowed = (List<String>) tp.get("categoryCodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> bagMap = (List<Map<String, Object>>) mc.getOrDefault("bagOrgMap", List.of());
        List<String> needed = bagMap.stream().map(r -> (String) r.get("categoryCode")).distinct().toList();
        List<String> mismatch = needed.stream().filter(c -> !allowed.contains(c)).toList();
        if (!mismatch.isEmpty()) {
            throw ApiException.conflict("TRANSFER_POINT_CATEGORY_MISMATCH",
                    "中转点 " + tp.get("code") + " 不接收类别 " + mismatch + "，类别适配不通过");
        }
        BigDecimal cap = Weight(tp.get("capacityKg"));
        BigDecimal used = Weight(tp.get("usedKg"));
        BigDecimal need = packageNetKg(mc);
        if (cap.subtract(used).compareTo(need) < 0) {
            throw ApiException.conflict("TRANSFER_POINT_CAPACITY_FULL",
                    "中转点剩余容量 " + cap.subtract(used) + "kg 小于本包 " + need + "kg，容量不足");
        }
    }

    // ============================ 三方/四方批准 ============================

    public record ApproveReq(String party, String scopeNote) {}

    @Transactional
    public Map<String, Object> approve(String caseCode, ApproveReq req, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        String st = (String) mc.get("status");
        if (!"APPROVAL_PENDING".equals(st) && !"APPROVED".equals(st)) {
            throw ApiException.conflict("APPROVAL_NOT_OPEN",
                    "案件状态 " + st + "：须先核实通过并选择补救方式，才能签署批准");
        }
        String party = resolveParty(req.party(), mc, user);
        if (req.scopeNote() == null || req.scopeNote().isBlank()) {
            throw ApiException.badRequest("SCOPE_NOTE_REQUIRED",
                    "批准必须附签署口径：" + scopeHint(party, (String) mc.get("remedyType")));
        }
        if ("ON_SITE_CORRECTION".equals(mc.get("remedyType"))) {
            // 厂内更正路径下四方确认口径各有法定内容，不能空泛代签
            ensureScopeKeyword(party, req.scopeNote());
        }
        db.update("DELETE FROM misload_approvals WHERE case_id=? AND party=?", id, party);
        db.insert("""
                INSERT INTO misload_approvals(case_id,party,org_id,action,scope_note,signer_name)
                VALUES (?,?,?, 'APPROVE', ?,?)
                """, id, party, partyOrgId(party, mc), req.scopeNote(), user.displayName());
        action(id, "PARTY_APPROVED", partyLabel(party) + "批准：" + req.scopeNote(), user.displayName());

        Long cnt = db.jdbc().queryForObject(
                "SELECT count(*) FROM misload_approvals WHERE case_id=? AND action='APPROVE'",
                Long.class, id);
        if (cnt != null && cnt == 4) {
            db.update("UPDATE misload_cases SET status='APPROVED' WHERE id=?", id);
            action(id, "ALL_PARTIES_APPROVED",
                    "A、B、承运方、处置厂四方批准齐备（三方责任批准 + 承运方历史运送说明）", user.displayName());
        }
        return detail(caseCode);
    }

    private void ensureScopeKeyword(String party, String note) {
        String required = switch (party) {
            case "HOSPITAL_A" -> "委托";
            case "HOSPITAL_B" -> "解除";
            case "PLANT" -> "保管";
            case "TRANSPORTER" -> "运送";
            default -> null;
        };
        if (required != null && !note.contains(required)) {
            throw ApiException.badRequest("SCOPE_NOTE_CONTENT_INVALID",
                    partyLabel(party) + " 的厂内更正确认必须载明「" + required + "」相关口径：" +
                            scopeHint(party, "ON_SITE_CORRECTION"));
        }
    }

    private String scopeHint(String party, String remedy) {
        return switch (party) {
            case "HOSPITAL_A" -> "A 确认当前委托的接管范围（仅对应袋码）";
            case "HOSPITAL_B" -> "B 确认被解除的责任范围（原 B 交接保留但停止新动作）";
            case "PLANT" -> "工厂确认厂内保管责任与更正后再接收";
            case "TRANSPORTER" -> "承运方确认历史运送说明（车次/路线/交接经过）";
            default -> "签署口径说明";
        };
    }

    @Transactional
    public Map<String, Object> withdraw(String caseCode, ApproveReq req, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        String st = (String) mc.get("status");
        if (TERMINAL.contains(st) || "REHANDED".equals(st) || "CORRECTED".equals(st)) {
            throw ApiException.conflict("REMEDY_ALREADY_EXECUTED",
                    "补救已执行/终结，同意不能撤回，只能按事故与文书流程处理");
        }
        String party = resolveParty(req.party(), mc, user);
        int n = db.update("DELETE FROM misload_approvals WHERE case_id=? AND party=? AND action='APPROVE'",
                id, party);
        if (n == 0) {
            throw ApiException.conflict("APPROVAL_NOT_FOUND", partyLabel(party) + " 尚未批准，无可撤回的同意");
        }
        db.insert("""
                INSERT INTO misload_actions(case_id,action,detail,actor_name)
                VALUES (?, 'APPROVAL_WITHDRAWN', ?,?)
                """, id, partyLabel(party) + "撤回同意" +
                (req.scopeNote() != null && !req.scopeNote().isBlank() ? "：" + req.scopeNote() : ""),
                user.displayName());
        db.update("UPDATE misload_cases SET status='APPROVAL_PENDING' WHERE id=? AND status='APPROVED'", id);
        return detail(caseCode);
    }

    /** 混箱安全分离批准：没有批准办法前保持待处理，系统不凭空拆两箱。 */
    @Transactional
    public Map<String, Object> approveSeparation(String caseCode, String method, String note, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        if (!"MIXED_A_B".equals(mc.get("composition"))) {
            throw ApiException.badRequest("NOT_MIXED_CASE", "仅 A/B 混箱案件需要安全分离批准");
        }
        if (method == null || method.isBlank()) {
            throw ApiException.badRequest("SEPARATION_METHOD_REQUIRED",
                    "必须说明经批准的安全分离办法；软件不会凭空把一箱拆成两箱");
        }
        action(id, "SEPARATION_APPROVED", "安全分离办法获批：" + method + "；" + (note == null ? "" : note),
                user.displayName());
        return detail(caseCode);
    }

    private boolean separationApproved(long caseId) {
        return db.list("SELECT id FROM misload_actions WHERE case_id=? AND action='SEPARATION_APPROVED'", caseId)
                .stream().findAny().isPresent();
    }

    // ============================ 路径一：原封转运重交 ============================

    @Transactional
    public Map<String, Object> departPlant(String caseCode, String driverName, String note, AppUser user) {
        Map<String, Object> mc = readyForRemedy(caseCode, "TRANSFER_REHAND");
        long id = ((Number) mc.get("id")).longValue();
        if ("MIXED_A_B".equals(mc.get("composition")) && !separationApproved(id)) {
            throw ApiException.conflict("MIXED_NO_SAFE_SEPARATION",
                    "A/B 混箱且未有可安全分离的批准办法，保持待处理，不能转运");
        }
        Map<String, Object> rh = activeRehandover(mc, true);
        long rhId = ((Number) rh.get("id")).longValue();
        db.update("UPDATE misload_rehandovers SET status='IN_TRANSIT', leave_plant_at=now(), driver_name=?, note=? WHERE id=?",
                driverName, note, rhId);
        // 物理移动第一段：厂 → 承运
        db.update("UPDATE boxes SET custody_party='TRANSPORTER', custody_org_id=?, custody_user_name=?, version=version+1 WHERE code=?",
                mc.get("transporterOrgId"), driverName, mc.get("boxCode"));
        custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_TRANSIT_OUT", "PLANT", "TRANSPORTER",
                ((Number) mc.get("transporterOrgId")).longValue(), user.displayName(),
                "原封转运离厂（第一段运输），重交单 " + rh.get("code") + "，司机 " + driverName);
        action(id, "REHANDOVER_DEPART", "包件原封离厂，发往中转点 " + mc.get("transferPointCode") +
                "（第一段运输），司机 " + driverName, user.displayName());
        return detail(caseCode);
    }

    public record ArriveReq(String receiverName, String returnReceiptCode, String note) {}

    @Transactional
    public Map<String, Object> arrivePoint(String caseCode, ArriveReq req, AppUser user) {
        Map<String, Object> mc = readyForRemedy(caseCode, "TRANSFER_REHAND");
        long id = ((Number) mc.get("id")).longValue();
        Map<String, Object> rh = activeRehandover(mc, false);
        long rhId = ((Number) rh.get("id")).longValue();
        if (!"IN_TRANSIT".equals(rh.get("status"))) {
            throw ApiException.conflict("REHANDOVER_NOT_IN_TRANSIT",
                    "重交单 " + rh.get("code") + " 尚未离厂在途，不能登记到点");
        }
        if (req.returnReceiptCode() != null && !req.returnReceiptCode().isBlank()) {
            assertReceiptUnique(req.returnReceiptCode(), rhId);
        }
        if (req.receiverName() == null || req.receiverName().isBlank()) {
            throw ApiException.badRequest("RECEIVER_REQUIRED", "中转点接收人必填");
        }
        db.update("""
                UPDATE misload_rehandovers SET status='RECEIVED', arrive_point_at=now(),
                  receiver_name=?, return_receipt_code=?, note=? WHERE id=?
                """, req.receiverName(), req.returnReceiptCode(), req.note(), rhId);

        // 容量占用
        Map<String, Object> tp = Views.of(db.one("SELECT * FROM transfer_points WHERE id=?", mc.get("transferPointId")));
        db.update("UPDATE transfer_points SET used_kg=used_kg+? WHERE id=?", packageNetKg(mc), tp.get("id"));

        // 物理移动第二段：承运 → 中转点（A 指定地点重新交接）
        db.update("""
                UPDATE boxes SET custody_party='TRANSFER_POINT', custody_org_id=NULL,
                  custody_user_name=?, version=version+1 WHERE code=?
                """, req.receiverName(), mc.get("boxCode"));
        custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_REHANDED", "TRANSPORTER", "TRANSFER_POINT",
                null, user.displayName(),
                "中转点 " + tp.get("code") + " 原封接收入库（第二段运输完成），接收人 " + req.receiverName());

        // 仅对核实为 A 的袋码更正归属；B 袋不动
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> bagMap = (List<Map<String, Object>>) mc.get("bagOrgMap");
        long claimedId = ((Number) mc.get("claimedOrgId")).longValue();
        String claimedCode = orgCode(claimedId);
        List<String> aBags = bagMap.stream()
                .filter(r -> claimedCode.equals(r.get("actualOrgCode")))
                .map(r -> (String) r.get("sealCode")).toList();
        reassignBags(claimedId, aBags);
        stopOldMandate(mc, "原封转运重交至中转点 " + tp.get("code") + "，旧 B 联单领取/处置权限停止新动作");
        db.update("UPDATE misload_cases SET status='REHANDED', rehandover_code=? WHERE id=?",
                rh.get("code"), id);
        action(id, "REHANDOVER_RECEIVED",
                "中转点重新交接完成，A 袋码 " + aBags + " 归属更正，重交单 " + rh.get("code") +
                        "；代价：较厂内更正多两段运输与等待", user.displayName());
        return detail(caseCode);
    }

    /** 旧司机重复退回回执：同一回执号不得二次登记，到点后迟到的退回一律拒收。 */
    @Transactional
    public Map<String, Object> registerReturnReceipt(String rhCode, String returnReceiptCode,
                                                     String driverName, AppUser user) {
        Map<String, Object> rh = db.one("SELECT * FROM misload_rehandovers WHERE code=? FOR UPDATE", rhCode);
        if (returnReceiptCode == null || returnReceiptCode.isBlank()) {
            throw ApiException.badRequest("RECEIPT_CODE_REQUIRED", "退回回执号必填");
        }
        if ("RECEIVED".equals(rh.get("status"))) {
            throw ApiException.conflict("REHANDOVER_ALREADY_RECEIVED",
                    "重交单 " + rhCode + " 已完成中转点接收，旧司机迟到的退回回执不再受理");
        }
        assertReceiptUnique(returnReceiptCode, ((Number) rh.get("id")).longValue());
        db.update("UPDATE misload_rehandovers SET return_receipt_code=? WHERE id=?",
                returnReceiptCode, rh.get("id"));
        db.insert("INSERT INTO misload_actions(case_id,action,detail,actor_name) VALUES (?,?,?,?)",
                rh.get("case_id"), "RETURN_RECEIPT_REGISTERED",
                "司机 " + driverName + " 交回退回回执 " + returnReceiptCode, user.displayName());
        return Views.of(db.one("SELECT * FROM misload_rehandovers WHERE id=?", rh.get("id")));
    }

    private void assertReceiptUnique(String receiptCode, long rhId) {
        List<Map<String, Object>> dup = db.list(
                "SELECT code FROM misload_rehandovers WHERE return_receipt_code=? AND id<>?",
                receiptCode, rhId);
        if (!dup.isEmpty() || db.list("SELECT id FROM misload_rehandovers WHERE id=? AND return_receipt_code=?",
                rhId, receiptCode).stream().findAny().isPresent()) {
            throw ApiException.conflict("DUPLICATE_RETURN_RECEIPT",
                    "退回回执 " + receiptCode + " 已登记过；旧司机重复提交的回执不能重复入账")
                    .with("receiptCode", receiptCode);
        }
    }

    private Map<String, Object> activeRehandover(Map<String, Object> mc, boolean createIfAbsent) {
        long id = ((Number) mc.get("id")).longValue();
        var existing = db.maybeOne("SELECT * FROM misload_rehandovers WHERE case_id=? ORDER BY id DESC LIMIT 1", id);
        if (existing.isPresent()) return Views.of(existing.get());
        if (!createIfAbsent) {
            throw ApiException.notFound("REHANDOVER_NOT_FOUND", "重交单尚未建立");
        }
        @SuppressWarnings("unchecked")
        List<String> bags = (List<String>) mc.get("bagSealCodes");
        String rhCode = Codes.next("RH");
        long rhId = db.insert("""
                INSERT INTO misload_rehandovers(code,case_id,case_code,transfer_point_id,
                  transfer_point_code,bag_seal_codes,status)
                VALUES (?,?,?,?,?,?::jsonb,'CREATED')
                """, rhCode, id, mc.get("code"), mc.get("transferPointId"),
                mc.get("transferPointCode"), Jsonx.write(bags));
        action(id, "REHANDOVER_CREATED", "生成原封转运重交单 " + rhCode, null);
        return Views.of(db.one("SELECT * FROM misload_rehandovers WHERE id=?", rhId));
    }

    // ============================ 路径二：厂内责任更正 ============================

    @Transactional
    public Map<String, Object> executeCorrection(String caseCode, AppUser user) {
        Map<String, Object> mc = readyForRemedy(caseCode, "ON_SITE_CORRECTION");
        long id = ((Number) mc.get("id")).longValue();
        if ("MIXED_A_B".equals(mc.get("composition")) && !separationApproved(id)) {
            throw ApiException.conflict("MIXED_NO_SAFE_SEPARATION",
                    "A/B 混箱且未有可安全分离的批准办法，保持待处理；不能在软件里凭空拆出两箱");
        }
        Map<String, Object> eligibility = evaluateEligibility(mc);
        if (Boolean.FALSE.equals(eligibility.get("plantCategoryQualified"))) {
            throw ApiException.conflict("PLANT_QUALIFICATION_MISSING",
                    "本厂不具备相应类别服务资格，不得纳入现场更正；请改走原封转运或事故流程");
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> bagMap = (List<Map<String, Object>>) mc.get("bagOrgMap");
        String claimedCode = orgCode(((Number) mc.get("claimedOrgId")).longValue());
        List<String> aBags = bagMap.stream()
                .filter(r -> claimedCode.equals(r.get("actualOrgCode")))
                .map(r -> (String) r.get("sealCode")).toList();
        List<String> bBags = bagMap.stream()
                .filter(r -> !claimedCode.equals(r.get("actualOrgCode")))
                .map(r -> (String) r.get("sealCode")).toList();
        if (aBags.isEmpty()) {
            throw ApiException.conflict("NO_A_BAG_TO_CORRECT", "没有核实为 A 来源的袋码，不能换发 A 的新委托");
        }

        String wrCode = Codes.next("WR");
        long wrId = db.insert("""
                INSERT INTO misload_mandate_reissues(code,case_id,case_code,hospital_org_id,
                  bag_seal_codes,old_manifest_code,status,note,issued_by_name)
                VALUES (?,?,?,?,?::jsonb,?,'ACTIVE',?,?)
                """, wrCode, id, mc.get("code"), mc.get("claimedOrgId"),
                Jsonx.write(aBags), mc.get("manifestCode"),
                "厂内责任更正换发；仅接管 A 袋码 " + aBags +
                        (bBags.isEmpty() ? "" : "；箱内其余 B 袋 " + bBags + " 仍归原 B 委托，不一并改归"),
                user.displayName());

        // A 的新委托只接管对应袋码
        reassignBags(((Number) mc.get("claimedOrgId")).longValue(), aBags);
        stopOldMandate(mc, "厂内责任更正换发新委托 " + wrCode + "，旧 B 联单对 A 袋码的领取/处置权限停止新动作");

        db.update("UPDATE misload_cases SET status='CORRECTED', new_mandate_code=? WHERE id=?", wrCode, id);
        action(id, "ON_SITE_CORRECTION_DONE",
                "厂内完成责任更正并换发领取依据 " + wrCode + "（不搬动实物）；A 确认当前委托、B 确认解除范围、" +
                        "工厂确认厂内保管、承运方确认历史运送；B 袋 " + bBags + " 不随案改归", user.displayName());
        custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_CORRECTED", "PLANT", "PLANT",
                ((Number) mc.get("plantOrgId")).longValue(), user.displayName(),
                "厂内责任更正完成，新委托 " + wrCode + " 仅覆盖 A 袋码；原 B 交接保留并被本案引用");
        return detail(caseCode);
    }

    /** 工厂再接收：更正后厂内重新接收，包件解冻回到正常处置队列。 */
    @Transactional
    public Map<String, Object> reaccept(String caseCode, String note, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        if (!"CORRECTED".equals(mc.get("status"))) {
            throw ApiException.conflict("NOT_CORRECTED", "只有厂内更正完成的案件才能办理再接收");
        }
        String restore = db.maybeOne("SELECT intake_at FROM manifests WHERE id=?", mc.get("manifestId"))
                .filter(r -> r.get("intakeAt") != null || r.get("intake_at") != null).isPresent()
                ? "PLANT_PENDING_CHECK" : "AT_PLANT";
        freezeBox((String) mc.get("boxCode"), restore);
        custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_REACCEPTED", "PLANT", "PLANT",
                ((Number) mc.get("plantOrgId")).longValue(), user.displayName(),
                "责任更正后处置厂再接收，解除冻结，凭新委托 " + mc.get("newMandateCode") + " 继续办理");
        action(id, "PLANT_REACCEPTED", "工厂再接收，冻结解除（状态 " + restore + "）；" + (note == null ? "" : note),
                user.displayName());
        return detail(caseCode);
    }

    // ============================ 已处置：事故与文书纠正 ============================

    public record IncidentReq(String description, String documentNo, String responsibleNote) {}

    @Transactional
    public Map<String, Object> reportIncident(String caseCode, IncidentReq req, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        if (req.description() == null || req.description().isBlank()) {
            throw ApiException.badRequest("INCIDENT_DESC_REQUIRED", "事故说明必填");
        }
        String sgCode = Codes.next("SG");
        db.insert("""
                INSERT INTO misload_incidents(code,case_id,case_code,document_no,description,
                  responsible_note,handler_name)
                VALUES (?,?,?,?,?,?,?)
                """, sgCode, id, caseCode, req.documentNo(), req.description(),
                req.responsibleNote(), user.displayName());
        db.update("UPDATE misload_cases SET remedy_type='INCIDENT_ONLY', status='INCIDENT_DOCUMENTED' WHERE id=?", id);
        action(id, "INCIDENT_DOCUMENTED",
                "已入处置后发现归属错误，登记事故与文书纠正 " + sgCode + "；不生成原封转运成功记录", user.displayName());
        custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_INCIDENT", "PLANT", "PLANT",
                ((Number) mc.get("plantOrgId")).longValue(), user.displayName(),
                "事故文书 " + sgCode + "：实物已处置，仅做文书/责任纠正，原封转运不可用");
        return detail(caseCode);
    }

    // ============================ 结清 / 撤销 ============================

    @Transactional
    public Map<String, Object> close(String caseCode, String note, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        String st = (String) mc.get("status");
        if ("REHANDED".equals(st)) {
            // 转运路径：实物已在中转点，箱不在厂，无需解冻
        } else if ("CORRECTED".equals(st)) {
            if ("MISLOAD_FROZEN".equals(boxStatus(mc.get("boxCode")))) {
                throw ApiException.conflict("REACCEPT_REQUIRED",
                        "厂内更正后须先办理工厂再接收、解除冻结，才能结清案件");
            }
        } else if ("INCIDENT_DOCUMENTED".equals(st)) {
            // 事故文书路径：实物已处置、原单已签收，结清时解除冻结恢复已签收箱状态，便于后续空箱取回
            if ("MISLOAD_FROZEN".equals(boxStatus(mc.get("boxCode")))) {
                freezeBox((String) mc.get("boxCode"), "PLANT_RECEIVED");
                custody.event("BOX", (String) mc.get("boxCode"), "MISLOAD_FREEZE_RELEASED",
                        "PLANT", "PLANT", ((Number) mc.get("plantOrgId")).longValue(), user.displayName(),
                        "事故文书纠正结清，解除错装冻结；归属以事故文书为准，原封转运不适用");
            }
        } else {
            throw ApiException.conflict("CASE_NOT_CLOSABLE",
                    "案件状态 " + st + " 不满足结清条件（须已转运重交/厂内更正并再接收/事故文书）");
        }
        db.update("UPDATE misload_cases SET status='CLOSED', closure_note=?, closed_by_name=?, closed_at=now() WHERE id=?",
                note, user.displayName(), id);
        action(id, "CASE_CLOSED", "案件结清：" + (note == null ? "" : note), user.displayName());
        return detail(caseCode);
    }

    @Transactional
    public Map<String, Object> cancel(String caseCode, String note, AppUser user) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        String st = (String) mc.get("status");
        if (TERMINAL.contains(st) || "REHANDED".equals(st) || "CORRECTED".equals(st)) {
            throw ApiException.conflict("CASE_NOT_CANCELLABLE", "补救已执行或已终结，不能撤销案件");
        }
        String restore = db.maybeOne("SELECT intake_at FROM manifests WHERE id=?", mc.get("manifestId"))
                .filter(r -> r.get("intakeAt") != null || r.get("intake_at") != null).isPresent()
                ? "PLANT_PENDING_CHECK" : "AT_PLANT";
        freezeBox((String) mc.get("boxCode"), restore);
        db.update("UPDATE misload_cases SET status='CANCELLED', closure_note=? WHERE id=?", note, id);
        action(id, "CASE_CANCELLED", "案件撤销并解除冻结：" + (note == null ? "" : note), user.displayName());
        return detail(caseCode);
    }

    // ============================ 处置联动闸门 ============================

    /** 冻结包件不得继续签收/组批处置。 */
    public void assertNoFrozenBoxesForManifest(long manifestId) {
        List<Map<String, Object>> frozen = db.list("""
                SELECT mi.box_code FROM manifest_items mi
                JOIN boxes b ON b.code=mi.box_code
                WHERE mi.manifest_id=? AND b.status='MISLOAD_FROZEN'
                """, manifestId);
        if (!frozen.isEmpty()) {
            String codes = frozen.stream().map(r -> (String) r.get("box_code")).reduce((a, b) -> a + "、" + b).orElse("");
            throw ApiException.conflict("MISLOAD_PACKAGE_FROZEN",
                    "箱 " + codes + " 处于错装案件冻结中，证据核实与补救完成前停止新的签收/处置动作")
                    .with("frozenBoxes", frozen.stream().map(r -> r.get("box_code")).toList());
        }
    }

    // ============================ 资格预判 ============================

    private Map<String, Object> evaluateEligibility(Map<String, Object> mc) {
        Map<String, Object> r = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> bagMap = (List<Map<String, Object>>) mc.getOrDefault("bagOrgMap", List.of());
        List<String> cats = bagMap.stream().map(x -> (String) x.get("categoryCode")).distinct().toList();
        Long plantOrgId = mc.get("plantOrgId") == null ? null : ((Number) mc.get("plantOrgId")).longValue();
        boolean plantOk = plantOrgId != null && !cats.isEmpty() && cats.stream().allMatch(c -> db.maybeOne("""
                SELECT id FROM plant_category_qual
                WHERE plant_org_id=? AND category_code=? AND status='VALID'
                """, plantOrgId, c).isPresent());
        r.put("plantCategoryQualified", plantOk);
        r.put("requiredCategories", cats);
        r.put("alreadyDisposed", disposed(mc));
        r.put("sealIntact", mc.get("sealIntact"));
        r.put("evidenceSufficient", mc.get("evidenceSufficient"));
        r.put("composition", mc.get("composition"));
        r.put("packageNetKg", packageNetKg(mc));
        if (mc.get("transferPointId") != null) {
            Map<String, Object> tp = Views.of(db.one("SELECT * FROM transfer_points WHERE id=?", mc.get("transferPointId")));
            r.put("transferPoint", tp);
            r.put("transferPointPermitValid", "VALID".equals(tp.get("permitStatus")));
            @SuppressWarnings("unchecked")
            List<String> allowed = (List<String>) tp.get("categoryCodes");
            r.put("transferPointCategoryMatched", cats.stream().allMatch(allowed::contains));
            r.put("transferPointCapacityKg", Weight(tp.get("capacityKg")).subtract(Weight(tp.get("usedKg"))));
        }
        return r;
    }

    // ============================ 辅助 ============================

    private Map<String, Object> readyForRemedy(String caseCode, String expectedType) {
        Map<String, Object> mc = lockCase(caseCode);
        long id = ((Number) mc.get("id")).longValue();
        if (disposed(mc)) {
            throw ApiException.conflict("MISLOAD_ALREADY_DISPOSED",
                    "包件已入处置，只能事故与文书纠正，不能生成原封转运成功");
        }
        if (!expectedType.equals(mc.get("remedyType"))) {
            throw ApiException.conflict("REMEDY_TYPE_MISMATCH",
                    "该案选择的补救方式为 " + mc.get("remedyType") + "，不能执行 " + expectedType);
        }
        Long cnt = db.jdbc().queryForObject(
                "SELECT count(*) FROM misload_approvals WHERE case_id=? AND action='APPROVE'",
                Long.class, id);
        if (cnt == null || cnt < 4) {
            List<String> done = db.list("SELECT party FROM misload_approvals WHERE case_id=?", id)
                    .stream().map(x -> (String) x.get("party")).toList();
            List<String> pending = PARTY_ORDER.stream().filter(p -> !done.contains(p)).toList();
            throw ApiException.conflict("APPROVAL_INCOMPLETE",
                    "尚缺 " + pending.stream().map(MisloadService::partyLabel).reduce((a, b) -> a + "、" + b).orElse("") +
                            " 的批准，不能执行补救")
                    .with("pendingParties", pending);
        }
        return mc;
    }

    private void requireVerified(Map<String, Object> mc) {
        String st = (String) mc.get("status");
        if (!"VERIFIED".equals(st) && !"APPROVAL_PENDING".equals(st) && !"APPROVED".equals(st)) {
            throw ApiException.conflict("VERIFICATION_REQUIRED",
                    "案件状态 " + st + "：须先由核实员确认实际袋码-机构关系且证据充分，才能选择补救方式");
        }
        if (!Boolean.TRUE.equals(mc.get("evidenceSufficient")) || !Boolean.TRUE.equals(mc.get("sealIntact"))) {
            throw ApiException.conflict("EVIDENCE_INSUFFICIENT", "证据不足或封口不完整，包件保持冻结");
        }
    }

    private boolean disposed(Map<String, Object> mc) {
        if (mc.get("manifestCode") == null) return false;
        String json = "[\"" + mc.get("manifestCode") + "\"]";
        Long cnt = db.jdbc().queryForObject(
                "SELECT count(*) FROM disposal_batches WHERE status='DISPOSED' AND manifest_codes @> ?::jsonb",
                Long.class, json);
        return cnt != null && cnt > 0;
    }

    private void stopOldMandate(Map<String, Object> mc, String reason) {
        long manifestId = ((Number) mc.get("manifestId")).longValue();
        int n = db.update("""
                UPDATE mandates SET status='CORRECTED_STOPPED', updated_at=now()
                WHERE manifest_id=? AND status IN ('ACTIVE','REVIEW_REQUIRED')
                """, manifestId);
        if (n > 0) {
            action(((Number) mc.get("id")).longValue(), "OLD_MANDATE_STOPPED", reason, null);
            custody.event("MANIFEST", (String) mc.get("manifestCode"), "MANDATE_CORRECTION_REFERENCED",
                    "HOSPITAL", "HOSPITAL", ((Number) mc.get("listedOrgId")).longValue(), null,
                    "原 B 交接不删除，被错装案件 " + mc.get("code") + " 引用更正；旧领取/处置权限停止新动作。" + reason);
        }
    }

    private void action(long caseId, String action, String detail, String actorName) {
        db.insert("INSERT INTO misload_actions(case_id,action,detail,actor_name) VALUES (?,?,?,?)",
                caseId, action, detail, actorName);
    }

    private Map<String, Object> lockCase(String code) {
        return Views.of(db.one("SELECT * FROM misload_cases WHERE code=? FOR UPDATE", code));
    }

    private Map<String, Object> orgByCode(String code, String type) {
        if (code == null || code.isBlank()) {
            throw ApiException.badRequest("ORG_REQUIRED", "必须指明主张来源机构 A");
        }
        return db.maybeOne("SELECT * FROM orgs WHERE code=? AND org_type=?", code.trim().toUpperCase(), type)
                .orElseThrow(() -> ApiException.notFound("ORG_NOT_FOUND",
                        "未找到机构 " + code + "（类型 " + type + "）"));
    }

    private String orgCode(long orgId) {
        return (String) db.one("SELECT code FROM orgs WHERE id=?", orgId).get("code");
    }

    /** JDBC 不支持数组绑定到 ANY(?)；案件覆盖袋数少，逐条更正归属，保证只改对应袋码。 */
    private void reassignBags(long orgId, List<String> sealCodes) {
        for (String seal : sealCodes) {
            db.update("UPDATE bags SET hospital_org_id=? WHERE seal_code=?", orgId, seal);
        }
    }

    private String resolveParty(String requested, Map<String, Object> mc, AppUser user) {
        if (user.is("ADMIN")) {
            if (requested == null || requested.isBlank()) {
                throw ApiException.badRequest("PARTY_REQUIRED", "管理员代操作须指明当事方");
            }
            if (!PARTIES.contains(requested)) throw ApiException.badRequest("PARTY_INVALID", "未知当事方 " + requested);
            return requested;
        }
        String derived;
        Long orgId = user.orgId();
        if (user.is("HOSPITAL") && eq(orgId, mc.get("claimedOrgId"))) derived = "HOSPITAL_A";
        else if (user.is("HOSPITAL") && eq(orgId, mc.get("listedOrgId"))) derived = "HOSPITAL_B";
        else if (user.is("TRANSPORTER") && eq(orgId, mc.get("transporterOrgId"))) derived = "TRANSPORTER";
        else if (user.is("PLANT") && eq(orgId, mc.get("plantOrgId"))) derived = "PLANT";
        else throw ApiException.forbidden("PARTY_MISMATCH",
                "当前账号机构不属于本案四方当事方，不能代为保存证据/批准");
        if (requested != null && !requested.isBlank() && !requested.equals(derived)) {
            throw ApiException.forbidden("PARTY_MISMATCH", "不能以其他当事方名义操作：" + requested);
        }
        return derived;
    }

    private boolean eq(Long a, Object b) {
        return a != null && b != null && a.longValue() == ((Number) b).longValue();
    }

    private Long partyOrgId(String party, Map<String, Object> mc) {
        return switch (party) {
            case "HOSPITAL_A" -> ((Number) mc.get("claimedOrgId")).longValue();
            case "HOSPITAL_B" -> ((Number) mc.get("listedOrgId")).longValue();
            case "TRANSPORTER" -> mc.get("transporterOrgId") == null ? null
                    : ((Number) mc.get("transporterOrgId")).longValue();
            case "PLANT" -> mc.get("plantOrgId") == null ? null
                    : ((Number) mc.get("plantOrgId")).longValue();
            default -> null;
        };
    }

    public static String partyLabel(String party) {
        return switch (party) {
            case "HOSPITAL_A" -> "来源医院 A";
            case "HOSPITAL_B" -> "联单登记医院 B";
            case "TRANSPORTER" -> "承运方";
            case "PLANT" -> "处置厂";
            default -> party;
        };
    }

    public static String compositionLabel(String c) {
        return switch (c) {
            case "SINGLE_A" -> "单一 A 来源箱";
            case "MIXED_A_B" -> "A/B 混箱";
            case "CONFLICT" -> "来源材料矛盾";
            default -> "归属未定";
        };
    }

    @SuppressWarnings("unchecked")
    private List<String> extractSealCodes(Object pgBags) {
        List<Object> rawBags = Jsonx.readList(pgText(pgBags));
        List<String> codes = new ArrayList<>();
        for (Object item : rawBags) {
            Map<String, Object> b = (Map<String, Object>) item;
            Object seal = b.get("sealCode");
            if (seal != null) codes.add(seal.toString());
        }
        return codes;
    }

    private BigDecimal packageNetKg(Map<String, Object> mc) {
        if (mc.get("boxRoundId") == null) return BigDecimal.ZERO;
        Map<String, Object> r = db.one("SELECT recognized_net_kg, seal_gross_kg, actual_tare_kg FROM box_rounds WHERE id=?",
                mc.get("boxRoundId"));
        BigDecimal net = r.get("recognized_net_kg") == null ? null : Weight(r.get("recognized_net_kg"));
        if (net == null && r.get("seal_gross_kg") != null) {
            net = Weight(r.get("seal_gross_kg")).subtract(Weight(r.get("actual_tare_kg")));
        }
        return net == null ? BigDecimal.ZERO : net;
    }

    private static BigDecimal Weight(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal b) return b;
        return new BigDecimal(o.toString());
    }

    private String pgText(Object pg) {
        if (pg == null) return "[]";
        if ("org.postgresql.util.PGobject".equals(pg.getClass().getName())) {
            try {
                return (String) pg.getClass().getMethod("getValue").invoke(pg);
            } catch (Exception e) {
                return "[]";
            }
        }
        return pg.toString();
    }
}
