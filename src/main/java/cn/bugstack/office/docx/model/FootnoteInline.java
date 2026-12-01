package cn.bugstack.office.docx.model;

/** Native Word footnote anchored at the current text position. */
public final class FootnoteInline implements DocxInline {
    private final String text;

    public FootnoteInline(String text) { this.text = text; }

    public String getText() { return text; }
}
