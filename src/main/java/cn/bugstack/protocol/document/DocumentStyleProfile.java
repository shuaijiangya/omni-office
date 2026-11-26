package cn.bugstack.protocol.document;

/**
 * 对外公开的内置文档样式画像。
 */
public enum DocumentStyleProfile {

    /** 通用技术文档样式。 */
    DEFAULT,

    /** 中英文统一字体、紧凑段落节奏的正式技术简报样式。 */
    BUSINESS_BRIEF,

    /** GJB 438C 软件开发文档样式。 */
    GJB_438C,
    WORD_NATIVE,
    ASSESSMENT_WORD,
    SRS, SDD, STD, STR, SUM, SDSR;

    public boolean usesWordTemplate() {
        return this != DEFAULT && this != BUSINESS_BRIEF && this != GJB_438C;
    }
}
