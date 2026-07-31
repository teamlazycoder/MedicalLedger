package com.medical.demo.service.consent;

import com.medical.demo.dto.request.ConsentGrantRequest;
import com.medical.demo.dto.response.ConsentResponse;
import com.medical.demo.exception.BusinessException;
import com.medical.demo.exception.ResourceNotFoundException;
import com.medical.demo.exception.UnauthorizedAccessException;
import com.medical.demo.model.*;
import com.medical.demo.model.enums.AccessAction;
import com.medical.demo.model.enums.ConsentStatus;
import com.medical.demo.model.enums.Role;
import com.medical.demo.repository.ConsentPolicyRepository;
import com.medical.demo.repository.DoctorRepository;
import com.medical.demo.repository.PatientRepository;
import com.medical.demo.service.audit.AuditService;
import com.medical.demo.service.events.EventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ConsentServiceImpl implements ConsentService {

    private final ConsentPolicyRepository consentPolicyRepository;
    private final PatientRepository patientRepository;
    private final DoctorRepository doctorRepository;
    private final AuditService auditService;
    private final EventPublisher eventPublisher;

    @Override
    @Transactional
    public ConsentPolicy grantConsent(Long patientId, ConsentGrantRequest request, User currentUser) {
        log.info("Granting consent: Patient={}, Doctor={}", patientId, request.getDoctorId());

        Patient patient = patientRepository.findById(patientId)
                .orElseThrow(() -> new ResourceNotFoundException("Patient not found"));

        // Verify patient is granting their own consent
        if (!patient.getUser().getId().equals(currentUser.getId())) {
            throw new UnauthorizedAccessException("You can only grant consent for your own records");
        }

        Doctor doctor = doctorRepository.findById(request.getDoctorId())
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));

        // Check for existing active consent
        consentPolicyRepository.findActiveConsent(patient, doctor, LocalDateTime.now())
                .ifPresent(c -> {
                    throw new BusinessException("Active consent already exists for this doctor");
                });

        // Validate dates
        if (request.getStartDate().isAfter(request.getEndDate())) {
            throw new BusinessException("End date must be after start date");
        }

        // Create new consent
        ConsentPolicy consent = new ConsentPolicy();
        consent.setPatient(patient);
        consent.setDoctor(doctor);
        consent.setRecordType(request.getRecordType());
        consent.setStartDate(request.getStartDate());
        consent.setEndDate(request.getEndDate());
        consent.setStatus(ConsentStatus.ACTIVE);
        consent.setPurpose(request.getPurpose());

        // Generate blockchain transaction ID
        String blockchainTxId = "tx_consent_" + System.currentTimeMillis() + "_" +
                patientId + "_" + request.getDoctorId();
        consent.setBlockchainTxId(blockchainTxId);

        consent = consentPolicyRepository.save(consent);

        // Log audit
        auditService.logAccess(null, patient, currentUser, AccessAction.GRANT_ACCESS,
                "Granted consent to Dr. " + doctor.getLastName());

        // Publish event
        eventPublisher.publishConsentGrantedEvent(consent);

        log.info("Consent granted successfully. ID: {}", consent.getId());
        return consent;
    }

    @Override
    @Transactional
    public ConsentPolicy revokeConsent(Long consentId, Long patientId, User currentUser) {
        log.info("Revoking consent: {}", consentId);

        ConsentPolicy consent = consentPolicyRepository.findById(consentId)
                .orElseThrow(() -> new ResourceNotFoundException("Consent not found"));

        // Verify consent belongs to patient
        if (!consent.getPatient().getId().equals(patientId)) {
            throw new BusinessException("Consent does not belong to this patient");
        }

        // Check if user has permission
        if (currentUser.getRole() != Role.ADMIN &&
                !consent.getPatient().getUser().getId().equals(currentUser.getId())) {
            throw new UnauthorizedAccessException("You can only revoke your own consents");
        }

        if (consent.getStatus() != ConsentStatus.ACTIVE) {
            throw new BusinessException("Consent is not active");
        }

        consent.setStatus(ConsentStatus.REVOKED);
        consent = consentPolicyRepository.save(consent);

        // Log audit
        auditService.logAccess(null, consent.getPatient(), currentUser,
                AccessAction.REVOKE_ACCESS, "Revoked consent for Dr. " +
                        consent.getDoctor().getLastName());

        // Publish event
        eventPublisher.publishConsentRevokedEvent(consent);

        log.info("Consent revoked successfully. ID: {}", consentId);
        return consent;
    }

    @Override
    @Transactional
    public ConsentPolicy renewConsent(Long consentId, LocalDateTime newEndDate) {
        ConsentPolicy consent = consentPolicyRepository.findById(consentId)
                .orElseThrow(() -> new ResourceNotFoundException("Consent not found"));

        if (consent.getStatus() != ConsentStatus.ACTIVE) {
            throw new BusinessException("Only active consents can be renewed");
        }

        consent.setEndDate(newEndDate);
        return consentPolicyRepository.save(consent);
    }

    @Override
    public List<ConsentResponse> getPatientConsents(Long patientId) {
        return consentPolicyRepository.findByPatientId(patientId)
                .stream()
                .map(this::mapToConsentResponse)
                .collect(Collectors.toList());
    }

    @Override
    public List<ConsentResponse> getDoctorConsents(Long doctorId) {
        return consentPolicyRepository.findByDoctorId(doctorId)
                .stream()
                .map(this::mapToConsentResponse)
                .collect(Collectors.toList());
    }

    @Override
    public ConsentResponse getConsentDetails(Long consentId) {
        ConsentPolicy consent = consentPolicyRepository.findById(consentId)
                .orElseThrow(() -> new ResourceNotFoundException("Consent not found"));
        return mapToConsentResponse(consent);
    }

    @Override
    public boolean verifyConsent(Long patientId, Long doctorId) {
        Patient patient = patientRepository.findById(patientId)
                .orElseThrow(() -> new ResourceNotFoundException("Patient not found"));

        Doctor doctor = doctorRepository.findById(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found"));

        return consentPolicyRepository.findActiveConsent(patient, doctor, LocalDateTime.now())
                .isPresent();
    }

    @Override
    @Scheduled(cron = "0 0 0 * * *") // Run daily at midnight
    @Transactional
    public void expireConsents() {
        List<ConsentPolicy> expiredConsents = consentPolicyRepository
                .findByStatusAndEndDateBefore(ConsentStatus.ACTIVE, LocalDateTime.now());

        for (ConsentPolicy consent : expiredConsents) {
            consent.setStatus(ConsentStatus.EXPIRED);
            consentPolicyRepository.save(consent);
        }

        if (!expiredConsents.isEmpty()) {
            log.info("Expired {} consents", expiredConsents.size());
        }
    }

    private ConsentResponse mapToConsentResponse(ConsentPolicy consent) {
        return ConsentResponse.builder()
                .id(consent.getId())
                .patientId(consent.getPatient().getId())
                .patientName(consent.getPatient().getFirstName() + " " + consent.getPatient().getLastName())
                .doctorId(consent.getDoctor().getId())
                .doctorName("Dr. " + consent.getDoctor().getFirstName() + " " + consent.getDoctor().getLastName())
                .recordType(consent.getRecordType())
                .startDate(consent.getStartDate())
                .endDate(consent.getEndDate())
                .status(consent.getStatus())
                .purpose(consent.getPurpose())
                .blockchainTxId(consent.getBlockchainTxId())
                .createdAt(consent.getCreatedAt())
                .updatedAt(consent.getUpdatedAt())
                .build();
    }
}
