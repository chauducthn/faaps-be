package vn.edu.fpt.faaps.appointment.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

public class AppointmentDtos {

    public record AvailabilitySlotDto(
            @Min(1) @Max(7) int dayOfWeek,
            @NotBlank String startTime,
            @NotBlank String endTime,
            /** yyyy-MM-dd when the hours are for that day only; null = every week. */
            String date
    ) {
        public AvailabilitySlotDto(int dayOfWeek, String startTime, String endTime) {
            this(dayOfWeek, startTime, endTime, null);
        }
    }

    public record ConfigureAvailabilityDto(
            @NotNull List<@Valid AvailabilitySlotDto> slots
    ) {}

    public record AvailableSlotDto(
            String startTime,
            String endTime
    ) {}

    public record AdvisorOptionDto(
            String id,
            String fullName,
            String email,
            boolean assigned,
            List<String> majors,
            List<String> cohorts
    ) {
        public AdvisorOptionDto(String id, String fullName, String email, boolean assigned) {
            this(id, fullName, email, assigned, List.of(), List.of());
        }
    }

    public record BookAppointmentDto(
            UUID advisorId,
            @NotBlank String startTime,
            String endTime,
            @NotBlank String reason,
            UUID advisingRequestId,
            @NotBlank String consultationMode,
            String preferredLocation
    ) {
        public BookAppointmentDto(UUID advisorId, String startTime, String reason, UUID advisingRequestId,
                String consultationMode, String preferredLocation) {
            this(advisorId, startTime, null, reason, advisingRequestId, consultationMode, preferredLocation);
        }
        public BookAppointmentDto(UUID advisorId, String startTime, String reason, UUID advisingRequestId) {
            this(advisorId, startTime, null, reason, advisingRequestId, "MEET", null);
        }
        public BookAppointmentDto(UUID advisorId, String startTime, String reason) {
            this(advisorId, startTime, null, reason, null, "MEET", null);
        }
    }

    public record UpdateAppointmentStatusDto(
            @NotBlank String status,
            String reason,
            String consultationSummary,
            String meetingLink,
            String location
    ) {
        public UpdateAppointmentStatusDto(String status, String reason) {
            this(status, reason, null, null, null);
        }
    }

    public record RescheduleAppointmentDto(
            @NotBlank String startTime,
            String endTime,
            String reason
    ) {
        public RescheduleAppointmentDto(String startTime, String reason) {
            this(startTime, null, reason);
        }
    }

    public record CancelAppointmentDto(
            String reason
    ) {}

    public record BulkDeleteHistoryDto(
            @NotNull List<UUID> ids
    ) {}

    public record BulkDeleteHistoryResultDto(
            int deletedCount
    ) {}

    public record AdvisorAppointmentDto(
            String id,
            String studentId,
            String studentName,
            String studentCode,
            String advisingRequestId,
            String startTime,
            String endTime,
            String reason,
            String status,
            String decisionNote,
            String consultationSummary,
            String createdAt,
            String consultationMode,
            String location,
            String meetingLink,
            String confirmedAt,
            String reportSubmittedAt
    ) {
        public AdvisorAppointmentDto(String id, String studentId, String studentName, String studentCode,
                String advisingRequestId, String startTime, String endTime, String reason, String status,
                String decisionNote, String consultationSummary, String createdAt) {
            this(id, studentId, studentName, studentCode, advisingRequestId, startTime, endTime, reason, status,
                    decisionNote, consultationSummary, createdAt, null, null, null, null, null);
        }
        public AdvisorAppointmentDto(String id, String studentId, String studentName, String studentCode,
                String startTime, String endTime, String reason, String status, String decisionNote,
                String consultationSummary, String createdAt) {
            this(id, studentId, studentName, studentCode, null, startTime, endTime, reason, status,
                    decisionNote, consultationSummary, createdAt, null, null, null, null, null);
        }

        public AdvisorAppointmentDto(String id, String studentId, String studentName, String studentCode,
                String startTime, String endTime, String reason, String status, String decisionNote, String createdAt) {
            this(id, studentId, studentName, studentCode, null, startTime, endTime, reason, status, decisionNote,
                    "COMPLETED".equalsIgnoreCase(status) ? decisionNote : null, createdAt, null, null, null, null, null);
        }
    }

    public record BookedAppointmentDto(
            String id,
            String studentId,
            String studentName,
            String studentCode,
            String advisorId,
            String advisorName,
            String advisingRequestId,
            String startTime,
            String endTime,
            String reason,
            String status,
            String decisionNote,
            String consultationSummary,
            String createdAt,
            String consultationMode,
            String location,
            String meetingLink,
            String confirmedAt,
            String reportSubmittedAt
    ) {
        public BookedAppointmentDto(String id, String studentId, String studentName, String studentCode,
                String advisorId, String advisorName, String startTime, String endTime, String reason,
                String status, String decisionNote, String consultationSummary, String createdAt) {
            this(id, studentId, studentName, studentCode, advisorId, advisorName, null, startTime, endTime,
                    reason, status, decisionNote, consultationSummary, createdAt, null, null, null, null, null);
        }

        public BookedAppointmentDto(String id, String studentId, String studentName, String studentCode,
                String advisorId, String advisorName, String startTime, String endTime, String reason,
                String status, String decisionNote, String createdAt) {
            this(id, studentId, studentName, studentCode, advisorId, advisorName, null, startTime, endTime, reason,
                    status, decisionNote, "COMPLETED".equalsIgnoreCase(status) ? decisionNote : null, createdAt,
                    null, null, null, null, null);
        }
    }
}
