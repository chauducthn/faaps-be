package vn.edu.fpt.faaps.user.service;

import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;
import vn.edu.fpt.faaps.user.service.AdminUserImportLoader.CohortInfo;

class AdminUserImportLoaderTest {

    private static CohortInfo cohort(String status, int maxTerms) {
        return new CohortInfo("id-" + status + maxTerms, "major", "AI", "K17", status, "ACTIVE", maxTerms);
    }

    @Test
    void sameCodeAndCohortKeepsTheOneWithACurriculum() {
        CohortInfo empty = cohort("ACTIVE", 0);
        CohortInfo full = cohort("ACTIVE", 9);
        assertSame(full, AdminUserImportLoader.better(empty, full));
        assertSame(full, AdminUserImportLoader.better(full, empty));
    }

    @Test
    void anActiveCohortWinsOverAnInactiveOne() {
        CohortInfo active = cohort("ACTIVE", 0);
        CohortInfo inactive = cohort("INACTIVE", 9);
        assertSame(active, AdminUserImportLoader.better(inactive, active));
        assertSame(active, AdminUserImportLoader.better(active, inactive));
    }
}
