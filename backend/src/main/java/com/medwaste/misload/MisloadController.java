package com.medwaste.misload;

import com.medwaste.auth.AppUser;
import com.medwaste.auth.AuthService;
import com.medwaste.web.CurrentUsers;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 错装归属核实与补救案件接口。
 * 角色约束在服务层按"案件四方当事方"进一步校验，控制器只做粗粒度角色限制。
 */
@RestController
@RequestMapping("/api/misload")
public class MisloadController {
    private final MisloadService service;

    public MisloadController(MisloadService service) {
        this.service = service;
    }

    @GetMapping("/transfer-points")
    public List<Map<String, Object>> points() {
        return service.transferPoints();
    }

    @GetMapping("/cases")
    public List<Map<String, Object>> list(@RequestParam(required = false, defaultValue = "ALL") String status) {
        return service.list(status);
    }

    @GetMapping("/cases/{code}")
    public Map<String, Object> detail(@PathVariable String code) {
        return service.detail(code);
    }

    public record CreateReq(String boxCode, String claimedOrgCode, String title, String description) {}

    @PostMapping("/cases")
    public Map<String, Object> create(@RequestBody CreateReq req, HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.create(req.boxCode(), req.claimedOrgCode(), req.title(), req.description(), u);
    }

    @PostMapping("/cases/{code}/evidence")
    public Map<String, Object> evidence(@PathVariable String code,
                                        @RequestBody MisloadService.EvidenceReq req,
                                        HttpServletRequest request) {
        return service.addEvidence(code, req, CurrentUsers.get(request));
    }

    @PostMapping("/cases/{code}/verify")
    public Map<String, Object> verify(@PathVariable String code,
                                      @RequestBody MisloadService.VerifyReq req,
                                      HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.verify(code, req, u);
    }

    @PostMapping("/cases/{code}/remedy")
    public Map<String, Object> remedy(@PathVariable String code,
                                      @RequestBody MisloadService.RemedyReq req,
                                      HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.chooseRemedy(code, req, u);
    }

    @PostMapping("/cases/{code}/approve")
    public Map<String, Object> approve(@PathVariable String code,
                                       @RequestBody MisloadService.ApproveReq req,
                                       HttpServletRequest request) {
        return service.approve(code, req, CurrentUsers.get(request));
    }

    @PostMapping("/cases/{code}/withdraw")
    public Map<String, Object> withdraw(@PathVariable String code,
                                        @RequestBody MisloadService.ApproveReq req,
                                        HttpServletRequest request) {
        return service.withdraw(code, req, CurrentUsers.get(request));
    }

    public record SeparationReq(String method, String note) {}

    @PostMapping("/cases/{code}/separation")
    public Map<String, Object> separation(@PathVariable String code,
                                          @RequestBody SeparationReq req,
                                          HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.approveSeparation(code, req.method(), req.note(), u);
    }

    public record DepartReq(String driverName, String note) {}

    @PostMapping("/cases/{code}/depart")
    public Map<String, Object> depart(@PathVariable String code,
                                      @RequestBody DepartReq req,
                                      HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "TRANSPORTER", "PLANT", "ADMIN");
        return service.departPlant(code, req.driverName(), req.note(), u);
    }

    @PostMapping("/cases/{code}/arrive-point")
    public Map<String, Object> arrivePoint(@PathVariable String code,
                                           @RequestBody MisloadService.ArriveReq req,
                                           HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "TRANSPORTER", "PLANT", "ADMIN");
        return service.arrivePoint(code, req, u);
    }

    public record ReturnReceiptReq(String returnReceiptCode, String driverName) {}

    @PostMapping("/rehandovers/{rhCode}/return-receipt")
    public Map<String, Object> returnReceipt(@PathVariable String rhCode,
                                             @RequestBody ReturnReceiptReq req,
                                             HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "TRANSPORTER", "ADMIN");
        return service.registerReturnReceipt(rhCode, req.returnReceiptCode(), req.driverName(), u);
    }

    @PostMapping("/cases/{code}/execute-correction")
    public Map<String, Object> correction(@PathVariable String code, HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.executeCorrection(code, u);
    }

    public record ReacceptReq(String note) {}

    @PostMapping("/cases/{code}/reaccept")
    public Map<String, Object> reaccept(@PathVariable String code,
                                        @RequestBody(required = false) ReacceptReq req,
                                        HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.reaccept(code, req == null ? null : req.note(), u);
    }

    @PostMapping("/cases/{code}/incident")
    public Map<String, Object> incident(@PathVariable String code,
                                        @RequestBody MisloadService.IncidentReq req,
                                        HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.reportIncident(code, req, u);
    }

    public record CloseReq(String note) {}

    @PostMapping("/cases/{code}/close")
    public Map<String, Object> close(@PathVariable String code,
                                     @RequestBody(required = false) CloseReq req,
                                     HttpServletRequest request) {
        AppUser u = CurrentUsers.get(request);
        AuthService.requireRole(u, "PLANT", "ADMIN");
        return service.close(code, req == null ? null : req.note(), u);
    }

    @PostMapping("/cases/{code}/cancel")
    public Map<String, Object> cancel(@PathVariable String code,
                                      @RequestBody(required = false) CloseReq req,
                                      HttpServletRequest request) {
        return service.cancel(code, req == null ? null : req.note(), CurrentUsers.get(request));
    }
}
