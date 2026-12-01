package io.github.fileserver.ssg;

/**
 * Build status enum - matches Jenkins/Hudson build statuses
 */
public enum BuildStatus {
    SUCCESS("success"),
    FAILURE("failure"),
    UNSTABLE("unstable"),
    ABORTED("aborted"),
    UNKNOWN("unknown");
    private final String cssClass;

    BuildStatus(String cssClass) {
        this.cssClass = cssClass;
    }
}
