package com.login.LoginBus.students.api;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Response DTO that combines a child's basic info with their two-step
 * driver-confirmed attendance status for a specific session (MORNING or AFTERNOON).
 *
 * Each session has two events:
 *   MORNING  : boarded (got on bus) → droppedOff (arrived at school)
 *   AFTERNOON: boarded (left school on bus) → droppedOff (arrived at bus stop / home)
 */
public class AttendanceWithChildDto {

    @JsonProperty("childId")
    private String childId;

    @JsonProperty("childName")
    private String childName;

    @JsonProperty("grade")
    private String grade;

    @JsonProperty("gender")
    private String gender;

    @JsonProperty("photoUrl")
    private String photoUrl;

    /** "MORNING" or "AFTERNOON" */
    @JsonProperty("session")
    private String session;

    /** true = driver confirmed the child boarded the bus */
    @JsonProperty("boarded")
    private boolean boarded;

    /** Epoch-millis of the boarding confirmation; null if not yet boarded */
    @JsonProperty("boardedAt")
    private Long boardedAt;

    /** true = driver confirmed the child was dropped off at their destination */
    @JsonProperty("droppedOff")
    private boolean droppedOff;

    /** Epoch-millis of the drop-off confirmation; null if not yet dropped off */
    @JsonProperty("droppedOffAt")
    private Long droppedOffAt;

    /** true = child was marked absent for this session */
    private boolean absent;

    /** Epoch-millis when the absence was recorded; null if not absent */
    @JsonProperty("absentAt")
    private Long absentAt;

    /** false = the child joined the bus after this session's journey, so there is nothing to take */
    @JsonProperty("attendanceRequired")
    private boolean attendanceRequired = true;

    public AttendanceWithChildDto() {}

    public AttendanceWithChildDto(String childId, String childName, String grade, String gender,
                                   String photoUrl, String session,
                                   boolean boarded, Long boardedAt,
                                   boolean droppedOff, Long droppedOffAt,
                                   boolean isAbsent, Long absentAt) {
        this.childId = childId;
        this.childName = childName;
        this.grade = grade;
        this.gender = gender;
        this.photoUrl = photoUrl;
        this.session = session;
        this.boarded = boarded;
        this.boardedAt = boardedAt;
        this.droppedOff = droppedOff;
        this.droppedOffAt = droppedOffAt;
        this.absent = isAbsent;
        this.absentAt = absentAt;
    }

    public String getChildId() { return childId; }
    public void setChildId(String childId) { this.childId = childId; }

    public String getChildName() { return childName; }
    public void setChildName(String childName) { this.childName = childName; }

    public String getGrade() { return grade; }
    public void setGrade(String grade) { this.grade = grade; }

    public String getGender() { return gender; }
    public void setGender(String gender) { this.gender = gender; }

    public String getPhotoUrl() { return photoUrl; }
    public void setPhotoUrl(String photoUrl) { this.photoUrl = photoUrl; }

    public String getSession() { return session; }
    public void setSession(String session) { this.session = session; }

    public boolean isBoarded() { return boarded; }
    public void setBoarded(boolean boarded) { this.boarded = boarded; }

    public Long getBoardedAt() { return boardedAt; }
    public void setBoardedAt(Long boardedAt) { this.boardedAt = boardedAt; }

    public boolean isDroppedOff() { return droppedOff; }
    public void setDroppedOff(boolean droppedOff) { this.droppedOff = droppedOff; }

    public Long getDroppedOffAt() { return droppedOffAt; }
    public void setDroppedOffAt(Long droppedOffAt) { this.droppedOffAt = droppedOffAt; }

    @JsonProperty("isAbsent")
    public boolean isAbsent() { return absent; }
    public void setAbsent(boolean absent) { this.absent = absent; }

    public Long getAbsentAt() { return absentAt; }
    public void setAbsentAt(Long absentAt) { this.absentAt = absentAt; }

    public boolean isAttendanceRequired() { return attendanceRequired; }
    public void setAttendanceRequired(boolean attendanceRequired) { this.attendanceRequired = attendanceRequired; }
}

