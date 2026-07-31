package com.medical.demo.service.record;

import com.medical.demo.dto.request.RecordUploadRequest;
import com.medical.demo.dto.response.RecordResponse;
import com.medical.demo.model.MedicalRecord;
import com.medical.demo.model.User;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

public interface RecordService {
    MedicalRecord uploadRecord(RecordUploadRequest request, User currentUser);
    MedicalRecord getRecordById(Long id);
    RecordResponse getRecordDetails(Long id);
    List<MedicalRecord> getPatientRecords(Long patientId, User currentUser);
    List<MedicalRecord> getDoctorRecords(Long doctorId);
    MedicalRecord updateRecord(Long id, MedicalRecord recordDetails, User currentUser);
    void deleteRecord(Long id, User currentUser);
    boolean verifyRecordOnBlockchain(Long recordId);
    byte[] downloadRecord(Long id, User currentUser);
    List<RecordResponse> getRecordAccessHistory(Long recordId);
}
