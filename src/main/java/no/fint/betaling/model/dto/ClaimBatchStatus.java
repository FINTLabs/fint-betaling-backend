package no.fint.betaling.model.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ClaimBatchStatus(Status status, long total, @JsonProperty("in progress") long inProgress,
                               long completed, long failed) {
    public enum Status {
        RUNNING, COMPLETED
    }
}
