package com.medical.demo.service.record;

import com.medical.demo.dto.request.RecordUploadRequest;
import com.medical.demo.dto.response.RecordResponse;
import com.medical.demo.exception.BusinessException;
import com.medical.demo.exception.ResourceNotFoundException;
import com.medical.demo.exception.UnauthorizedAccessException;
import com.medical.demo.model.*;
import com.medical.demo.model.enums.AccessAction;
import com.medical.demo.model.enums.Role;
import com.medical.demo.repository.*;
import com.medical.demo.service.consent.ConsentService;
import com.medical.demo.service.events.EventPublisher;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class RecordServiceImpl implements RecordService {

    private final MedicalRecordRepository recordRepository;
    private final PatientRepository patientRepository;
    private final DoctorRepository doctorRepository;
    private final AuditLogRepository auditLogRepository;
    private final ConsentService consentService;
    private final RecordEncryptionService encryptionService;
    private final EventPublisher eventPublisher;
    private final HttpServletRequest request;

    @Value("${app.encryption.enabled:true}")
    private boolean encryptionEnabled;

    @Override
    @Transactional
    public MedicalRecord uploadRecord(RecordUploadRequest uploadRequest, User currentUser) {
        Patient patient = patientRepository.findById(uploadRequest.getPatientId())
                .orElseThrow(() -> new ResourceNotFoundException("Patient not found"));

        // Verify consent if doctor is uploading
        if (currentUser.getRole() == Role.DOCTOR) {
            Doctor doctor = doctorRepository.findByUserId(currentUser.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("Doctor profile not found"));

            if (!consentService.verifyConsent(patient.getId(), doctor.getId())) {
                throw new UnauthorizedAccessException("No active consent to upload records for this patient");
            }
        }

        MultipartFile file = uploadRequest.getFile();

        // Encrypt file content if enabled
        String encryptionKey = UUID.randomUUID().toString();
        byte[] fileContent;
        try {
            fileContent = encryptionEnabled ?
                    encryptionService.encrypt(file.getBytes(), encryptionKey).getBytes() :
                    file.getBytes();
        } catch (IOException e) {
            throw new BusinessException("Failed to process file: " + e.getMessage());
        }

        // Generate IPFS hash (simulated for hackathon)
        String ipfsHash = generateIpfsHash(file.getOriginalFilename(), fileContent);

        // Create medical record
        MedicalRecord record = new MedicalRecord();
        record.setPatient(patient);
        record.setDoctor(currentUser.getRole() == Role.DOCTOR ?
                doctorRepository.findByUserId(currentUser.getId()).orElse(null) : null);
        record.setRecordType(uploadRequest.getRecordType());
        record.setFileName(file.getOriginalFilename());
        record.setFileSize(file.getSize());
        record.setIpfsHash(ipfsHash);
        record.setEncryptionKey(encryptionKey);
        record.setDescription(uploadRequest.getDescription());
        record.setDiagnosis(uploadRequest.getDiagnosis());
        record.setTreatment(uploadRequest.getTreatment());
        record.setBlockchainTxId(generateBlockchainTxId());

        record = recordRepository.save(record);

        // Create audit log
        createAuditLog(record, patient, currentUser, AccessAction.UPLOAD);

        // Publish event
        eventPublisher.publishRecordUploadedEvent(record);

        log.info("Medical record uploaded: {} for patient: {}", record.getId(), patient.getId());
        return record;
    }

    @Override
    public MedicalRecord getRecordById(Long id) {
        return recordRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Record not found with id: " + id));
    }

    @Override
    public RecordResponse getRecordDetails(Long id) {
        MedicalRecord record = getRecordById(id);
        if (record.getIsDeleted()) {
            throw new ResourceNotFoundException("Record has been deleted");
        }
        return mapToRecordResponse(record);
    }

    @Override
    public List<MedicalRecord> getPatientRecords(Long patientId, User currentUser) {
        Patient patient = patientRepository.findById(patientId)
                .orElseThrow(() -> new ResourceNotFoundException("Patient not found"));

        // Verify access rights
        if (currentUser.getRole() == Role.PATIENT) {
            Patient currentPatient = patientRepository.findByUserId(currentUser.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("Patient profile not found"));
            if (!currentPatient.getId().equals(patientId)) {
                throw new UnauthorizedAccessException("Cannot access another patient's records");
            }
        } else if (currentUser.getRole() == Role.DOCTOR) {
            Doctor doctor = doctorRepository.findByUserId(currentUser.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("Doctor profile not found"));
            if (!consentService.verifyConsent(patientId, doctor.getId())) {
                throw new UnauthorizedAccessException("No active consent to view records");
            }
        }

        // Update access count
        List<MedicalRecord> records = recordRepository.findByPatientIdAndIsDeletedFalse(patientId);
        records.forEach(record -> {
            record.setAccessCount(record.getAccessCount() + 1);
            recordRepository.save(record);

            // Create audit log for each record viewed
            createAuditLog(record, patient, currentUser, AccessAction.VIEW);
        });

        return records;
    }

    @Override
    public List<MedicalRecord> getDoctorRecords(Long doctorId) {
        Doctor doctor = doctorRepository.findById(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));
        return recordRepository.findByDoctorIdAndIsDeletedFalse(doctorId);
    }

    @Override
    @Transactional
    public MedicalRecord updateRecord(Long id, MedicalRecord recordDetails, User currentUser) {
        MedicalRecord record = getRecordById(id);

        // Verify access
        verifyRecordAccess(record, currentUser, AccessAction.UPDATE);

        record.setDescription(recordDetails.getDescription());
        record.setDiagnosis(recordDetails.getDiagnosis());
        record.setTreatment(recordDetails.getTreatment());

        record = recordRepository.save(record);

        createAuditLog(record, record.getPatient(), currentUser, AccessAction.UPDATE);

        log.info("Medical record updated: {}", record.getId());
        return record;
    }

    @Override
    @Transactional
    public void deleteRecord(Long id, User currentUser) {
        MedicalRecord record = getRecordById(id);

        verifyRecordAccess(record, currentUser, AccessAction.DELETE);

        record.setIsDeleted(true);
        recordRepository.save(record);

        createAuditLog(record, record.getPatient(), currentUser, AccessAction.DELETE);

        log.info("Medical record soft deleted: {}", record.getId());
    }

    @Override
    public boolean verifyRecordOnBlockchain(Long recordId) {
        MedicalRecord record = getRecordById(recordId);

        // Simulated blockchain verification
        String storedHash = record.getIpfsHash();
        String blockchainTxId = record.getBlockchainTxId();

        // In a real implementation, this would query the blockchain
        boolean isValid = blockchainTxId != null && !blockchainTxId.isEmpty();

        log.info("Record verification: {} - Valid: {}", recordId, isValid);
        return isValid;
    }

    @Override
    public byte[] downloadRecord(Long id, User currentUser) {
        MedicalRecord record = getRecordById(id);

        verifyRecordAccess(record, currentUser, AccessAction.DOWNLOAD);

        // In a real implementation, this would fetch from IPFS and decrypt
        // For hackathon, return simulated content
        String content = "Medical Record Content for ID: " + id +
                "\nPatient: " + record.getPatient().getFirstName() + " " + record.getPatient().getLastName() +
                "\nType: " + record.getRecordType() +
                "\nDescription: " + record.getDescription() +
                "\nBlockchain TX: " + record.getBlockchainTxId();

        createAuditLog(record, record.getPatient(), currentUser, AccessAction.DOWNLOAD);

        return content.getBytes();
    }

    @Override
    public List<RecordResponse> getRecordAccessHistory(Long recordId) {
        List<AuditLog> auditLogs = auditLogRepository.findByRecordId(recordId);

        return auditLogs.stream()
                .map(log -> RecordResponse.builder()
                        .id(log.getRecord().getId())
                        .patientName(log.getPatient().getFirstName() + " " + log.getPatient().getLastName())
                        .doctorName(log.getActor().getUsername())
                        .createdAt(log.getCreatedAt())
                        .build())
                .collect(Collectors.toList());
    }

    private void verifyRecordAccess(MedicalRecord record, User currentUser, AccessAction action) {
        if (currentUser.getRole() == Role.PATIENT) {
            Patient patient = patientRepository.findByUserId(currentUser.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("Patient profile not found"));
            if (!record.getPatient().getId().equals(patient.getId())) {
                throw new UnauthorizedAccessException("Cannot " + action + " another patient's record");
            }
        } else if (currentUser.getRole() == Role.DOCTOR) {
            Doctor doctor = doctorRepository.findByUserId(currentUser.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("Doctor profile not found"));
            if (!consentService.verifyConsent(record.getPatient().getId(), doctor.getId())) {
                throw new UnauthorizedAccessException("No active consent to " + action + " this record");
            }
        }
    }

    private void createAuditLog(MedicalRecord record, Patient patient, User actor, AccessAction action) {
        AuditLog auditLog = new AuditLog();
        auditLog.setRecord(record);
        auditLog.setPatient(patient);
        auditLog.setActor(actor);
        auditLog.setAction(action);
        auditLog.setIpAddress(request.getRemoteAddr());
        auditLog.setUserAgent(request.getHeader("User-Agent"));
        auditLog.setBlockchainTxId(record.getBlockchainTxId());

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("recordType", record.getRecordType());
        metadata.put("fileName", record.getFileName());
        auditLog.setMetadata(metadata);

        auditLogRepository.save(auditLog);
    }

    private RecordResponse mapToRecordResponse(MedicalRecord record) {
        return RecordResponse.builder()
                .id(record.getId())
                .patientId(record.getPatient().getId())
                .patientName(record.getPatient().getFirstName() + " " + record.getPatient().getLastName())
                .doctorId(record.getDoctor() != null ? record.getDoctor().getId() : null)
                .doctorName(record.getDoctor() != null ?
                        "Dr. " + record.getDoctor().getFirstName() + " " + record.getDoctor().getLastName() : null)
                .recordType(record.getRecordType())
                .fileName(record.getFileName())
                .fileSize(record.getFileSize())
                .ipfsHash(record.getIpfsHash())
                .blockchainTxId(record.getBlockchainTxId())
                .description(record.getDescription())
                .diagnosis(record.getDiagnosis())
                .treatment(record.getTreatment())
                .accessCount(record.getAccessCount())
                .createdAt(record.getCreatedAt())
                .updatedAt(record.getUpdatedAt())
                .build();
    }

    private String generateIpfsHash(String fileName, byte[] content) {
        // Simulated IPFS hash generation
        String combined = fileName + Arrays.toString(content) + LocalDateTime.now();
        return "Qm" + Integer.toHexString(combined.hashCode());
    }

    private String generateBlockchainTxId() {
        return "tx_" + UUID.randomUUID().toString().substring(0, 16);
    }
}
