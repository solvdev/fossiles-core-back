package com.fossiles.fossilescorebackend.application.dto.response;

import java.util.Set;

public record PayrollAccessResponse(Set<String> groups, boolean canPrepare, boolean canApprove,
                                    boolean canViewProfiles, boolean canEditProfiles) {
}
