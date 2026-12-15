"""Recreate the built-in Word examples with python-docx 1.2.0. Not needed at runtime."""
from pathlib import Path

from docx import Document
from docx.enum.style import WD_STYLE_TYPE
from docx.enum.table import WD_CELL_VERTICAL_ALIGNMENT
from docx.enum.text import WD_TAB_ALIGNMENT
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Mm, Pt, RGBColor

DEST = Path(__file__).resolve().parents[1] / "src/main/resources/templates"


def tag(parent, name, **attrs):
    obj = OxmlElement("w:" + name)
    for key, value in attrs.items():
        obj.set(qn("w:" + key), str(value))
    parent.append(obj)
    return obj


def font(style, size, color, bold=False):
    f = style.font
    f.name, f.size, f.color.rgb, f.bold = "Arial", Pt(size), RGBColor.from_string(color), bold
    style.element.get_or_add_rPr().rFonts.set(qn("w:eastAsia"), "PingFang SC")


def make(key, title, label, accent, shade, sections):
    doc = Document()
    doc.core_properties.title = title
    doc.core_properties.author = "Omni Office"
    doc.core_properties.comments = ""
    section = doc.sections[0]
    section.page_width, section.page_height = Mm(210), Mm(297)
    section.left_margin = section.right_margin = Mm(21)
    section.top_margin, section.bottom_margin = Mm(23), Mm(22)
    section.header_distance, section.footer_distance = Mm(11), Mm(12)
    for name, size, color, bold, before, after, line in [
        ("Normal", 11, "27354A", False, 0, 5, 1.4),
        ("Report name", 24, "13223C", True, 8, 6, 1.15),
        ("Heading 1", 15, accent, True, 15, 7, 1.15),
        ("Column label", 10, accent, True, 0, 0, 1.2),
        ("Cell value", 10, "23344F", False, 0, 0, 1.28),
        ("Margin note", 9, "62738C", False, 0, 0, 1.15),
    ]:
        style = doc.styles[name] if name in doc.styles else doc.styles.add_style(name, WD_STYLE_TYPE.PARAGRAPH)
        font(style, size, color, bold)
        fmt = style.paragraph_format
        fmt.space_before, fmt.space_after, fmt.line_spacing = Pt(before), Pt(after), line
        fmt.keep_with_next = name in ("Report name", "Heading 1", "Column label")
        fmt.widow_control = True
    for part, border in [(section.header, "bottom"), (section.footer, "top")]:
        p = part.paragraphs[0]
        p.style = "Margin note"
        p.paragraph_format.tab_stops.add_tab_stop(Mm(167), WD_TAB_ALIGNMENT.RIGHT)
        tag(tag(p._p.get_or_add_pPr(), "pBdr"), border, val="single", sz=6, space=6, color="DBE3EF")
        if border == "bottom":
            font(p.add_run(label), 9, accent, True)
            p.add_run("\t" + title)
        else:
            p.add_run("Omni Office\t")
            tag(p._p, "fldSimple", instr="PAGE")
            p.add_run("  /  ")
            tag(p._p, "fldSimple", instr="NUMPAGES")
    doc.add_paragraph(title, "Report name")
    for number, (heading, content) in enumerate(sections, 1):
        doc.add_heading(f"{number}  {heading}", level=1)
        if isinstance(content, str):
            doc.add_paragraph(content)
            continue
        sizes, labels, sample = content
        assert sum(sizes) == 168
        table = doc.add_table(rows=2, cols=len(labels))
        table.autofit = False
        for col, width in zip(table.columns, sizes):
            col.width = Mm(width)
        props = table._tbl.tblPr
        borders = tag(props, "tblBorders")
        for edge in ("top", "left", "bottom", "right", "insideH", "insideV"):
            tag(borders, edge, val="single", sz=5, color="D6E1ED")
        pad = tag(props, "tblCellMar")
        for side, width in (("top", 110), ("left", 125), ("bottom", 110), ("right", 125)):
            tag(pad, side, w=width, type="dxa")
        for i, data in enumerate([labels, sample]):
            row = table.rows[i]
            tag(row._tr.get_or_add_trPr(), "cantSplit")
            if not i:
                tag(row._tr.get_or_add_trPr(), "tblHeader")
            for cell, width, value in zip(row.cells, sizes, data):
                cell.width = Mm(width)
                cell.vertical_alignment = WD_CELL_VERTICAL_ALIGNMENT.CENTER
                if not i:
                    tag(cell._tc.get_or_add_tcPr(), "shd", fill=shade)
                p = cell.paragraphs[0]
                p.style = "Cell value" if i else "Column label"
                p.add_run(value)
    doc.save(DEST / (key + ".docx"))


if __name__ == "__main__":
    DEST.mkdir(parents=True, exist_ok=True)
    make("design", "软件设计说明", "SOFTWARE DESIGN", "2055A7", "E9F1FF", [
        ("设计概述", "简述系统的使用场景、关键职责与设计边界。"),
        ("类设计", ([48, 49, 71], ["类名", "核心方法", "职责"], ["类名示例", "方法示例", "说明对象负责的业务规则"])),
        ("接口与输入输出", ([40, 43, 41, 44], ["接口或方法", "输入", "输出", "异常处理"],
                       ["接口名称", "参数及约束", "返回值及含义", "异常条件及响应"])),
    ])
    make("requirements", "软件需求规格说明", "SOFTWARE REQUIREMENTS", "006B61", "E1F5F0", [
        ("范围与目标", "明确服务对象、核心场景和系统边界。"),
        ("功能需求", ([26, 36, 62, 44], ["编号", "功能", "触发条件与处理规则", "预期结果"],
                  ["需求标识", "功能名称", "描述用户操作与系统行为", "可观察的结果"])),
        ("验收条件", ([27, 50, 42, 49], ["需求编号", "前置条件", "操作", "通过标准"],
                  ["关联编号", "测试数据与状态", "用户操作", "明确的判断条件"])),
    ])
    make("analysis", "数据分析报告", "DATA ANALYSIS", "904614", "FFF0DF", [
        ("分析范围", "说明分析目的、数据来源、统计周期和指标口径。"),
        ("关键指标", ([40, 41, 39, 48], ["指标", "基期", "本期", "变化与说明"],
                  ["指标名称", "基期值及单位", "本期值及单位", "变化量及计算口径"])),
        ("发现与建议", "依据指标变化说明发现、局限与后续建议，区分事实和待验证的解释。"),
    ])
