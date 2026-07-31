package com.medical.demo.service.audit;

import com.medical.demo.dto.response.AuditLogResponse;
import com.medical.demo.model.*;
import com.medical.demo.model.enums.AccessAction;
import com.medical.demo.repository.AuditLogRepository;
import com.medical.demo.service.blockchain.BlockchainService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuditServiceImpl implements AuditService {

    private final AuditLogRepository auditLogRepository;
    private final BlockchainService blockchainService;
    private final HttpServletRequest request;

    @Override
    @Transactional
    public void logAccess(MedicalRecord record, Patient patient, User actor,
                          AccessAction action, String description) {
        try {
            AuditLog auditLog = new AuditLog();
            auditLog.setRecord(record);
            auditLog.setPatient(patient);
            auditLog.setActor(actor);
            auditLog.setAction(action);
            auditLog.setIpAddress(getClientIp());
            auditLog.setUserAgent(request.getHeader("User-Agent"));

            Map<String, Object> metadata = new HashMap<>();
            metadata.put("description", description);
            metadata.put("timestamp", System.currentTimeMillis());

            if (record != null) {
                metadata.put("recordId", record.getId());
                metadata.put("recordType", record.getRecordType().toString());
            }

            auditLog.setMetadata(metadata);

            // Log to blockchain (async)
            try {
                Map<String, Object> accessData = new HashMap<>();
                accessData.put("patientId", patient.getId().toString());
                accessData.put("actorId", actor.getId().toString());
                accessData.put("action", action.toString());
                String txId = blockchainService.logAccess(accessData);
                auditLog.setBlockchainTxId(txId);
            } catch (Exception e) {
                log.warn("Failed to log access to blockchain", e);
            }

            auditLogRepository.save(auditLog);

        } catch (Exception e) {
            log.error("Failed to create audit log", e);
        }
    }

    @Override
    public List<AuditLog> getPatientAuditLogs(Long patientId) {
        return auditLogRepository.findByPatientId(patientId);
    }

    @Override
    public List<AuditLog> getDoctorAuditLogs(Long doctorId) {
        return auditLogRepository.findByActorId(doctorId);
    }

    @Override
    public List<AuditLog> getRecordAuditLogs(Long recordId) {
        return auditLogRepository.findByRecordId(recordId);
    }

    @Override
    public List<AuditLog> getGlobalAuditLogs() {
        return auditLogRepository.findAll();
    }

    @Override
    public List<AuditLog> getAuditLogsByRecord(Long recordId) {
        return auditLogRepository.findByRecordId(recordId);
    }

    @Override
    public Map<String, Object> exportAuditReport() {
        Map<String, Object> report = new HashMap<>();
        List<AuditLog> allLogs = auditLogRepository.findAll();

        report.put("totalLogs", allLogs.size());
        report.put("generatedAt", LocalDateTime.now().toString());
        report.put("logs", allLogs.stream()
                .map(this::mapToAuditLogResponse)
                .collect(Collectors.toList()));

        return report;
    }

    private String getClientIp() {
        String xfHeader = request.getHeader("X-Forwarded-For");
        if (xfHeader == null) {
            return request.getRemoteAddr();
        }
        return xfHeader.split(",")[0];
    }

    private AuditLogResponse mapToAuditLogResponse(AuditLog auditLog) {
        return AuditLogResponse.builder()
                .id(auditLog.getId())
                .recordId(auditLog.getRecord() != null ? auditLog.getRecord().getId() : null)
                .patientName(auditLog.getPatient() != null ?
                        auditLog.getPatient().getFirstName() + " " + auditLog.getPatient().getLastName() : null)
                .actorName(auditLog.getActor().getUsername())
                .actorRole(auditLog.getActor().getRole().toString())
                .action(auditLog.getAction())
                .ipAddress(auditLog.getIpAddress())
                .userAgent(auditLog.getUserAgent())
                .blockchainTxId(auditLog.getBlockchainTxId())
                .metadata(auditLog.getMetadata())
                .timestamp(auditLog.getCreatedAt())
                .build();
    }
}
