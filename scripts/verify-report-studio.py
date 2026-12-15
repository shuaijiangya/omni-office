"""Live, billable acceptance check. Only sends the synthetic example below to a configured Studio."""
import argparse
from hashlib import sha256
from base64 import b64encode
from io import BytesIO
import json
import re
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request, urlopen
from uuid import uuid4
from zipfile import ZipFile
import xml.etree.ElementTree as ET

API = "/v1/report-agent/authoring"
SOURCE = "会议室预约系统支持创建预约与取消预约。同一会议室的预约时段不得重叠。创建预约成功时返回预约编号，冲突时返回冲突原因。仅预约发起人可取消预约。"
PROMPT = ("为会议室预约系统编写简明的软件设计说明。"
          "设计概述用一段话说明预约与取消的业务规则。"
          "在类设计表中使用 BookingService 和 BookingRepository 两个类，分别负责预约业务和数据持久化。"
          "接口表列出 createBooking 和 cancelBooking 两个方法的输入、输出与异常处理。")
EDIT = "请将设计概述改写成两段。第一段概括系统的用途，第二段专门解释时段冲突和取消权限，明确只有预约发起人可以取消。保留原有的业务规则。"


def call(path, payload=None, binary=False, method=None):
    if isinstance(payload, dict):
        if path.startswith(API):
            payload["clientTurnId"] = uuid4().hex
        payload = json.dumps(payload, ensure_ascii=False).encode()
        headers = {"Content-Type": "application/json"}
    else:
        headers = {"Content-Type": "application/octet-stream"}
    try:
        with urlopen(Request(base + path, payload, headers, method=method), timeout=120) as response:
            data = response.read()
            return data if binary else json.loads(data)
    except HTTPError as exc:
        raise RuntimeError((path, exc.code, exc.read()[:700].decode(errors="replace"))) from exc


def wait(state, expected):
    print(base + "/?id=" + state["id"], flush=True)
    deadline = time.monotonic() + 360
    while state["status"] == "running" and time.monotonic() < deadline:
        time.sleep(1)
        state = call(API + "/" + state["id"])
    print(state["status"], state.get("currentVersion"), state.get("error", ""), flush=True)
    assert state["status"] == expected, state.get("turns", [])[-1:]
    return state


def check_version(state, source, folder=None):
    folder = folder or output
    version = state["currentVersion"]
    path = API + "/" + state["id"] + "/versions/" + version + "/"
    data = call(path + "document.docx", binary=True)
    assert b64encode(sha256(data).digest()).decode("ascii") == state["versions"][-1]["sha256"]
    (folder / (version + ".docx")).write_bytes(data)
    with ZipFile(BytesIO(data)) as doc, ZipFile(BytesIO(source)) as origin:
        assert doc.testzip() is None
        for name in ["word/styles.xml", "word/header1.xml", "word/footer1.xml"]:
            assert doc.read(name) == origin.read(name), name
        root = ET.fromstring(doc.read("word/document.xml"))
        assert len(root.findall(".//{*}tbl")) == 2
        if args.style_check:
            # The demo uses a distinct heading color and header color. Check every table in both versions.
            ns = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
            def colors(element):
                return {c.get(ns + "val") for c in element.findall(".//{*}r/{*}rPr/{*}color")}
            assert sum("163F8C" in colors(p) for p in root.findall("./{*}body/{*}p")) == 3
            for table in root.findall(".//{*}tbl"):
                assert "175A71" in colors(table.find("./{*}tr"))
            assert state["contentTemplate"]["styleTemplateId"]
            assert state["contentTemplate"]["typography"]["heading1"]["color"] == "#163F8C"
            assert state["contentTemplate"]["typography"]["tableHeader"]["color"] == "#175A71"
            assert state["sources"][0]["name"] == "会议室预约规则.txt"
        text = "".join(t.text or "" for t in root.findall(".//{*}t"))
        if args.visual_check:
            assert "1  预约设计概述" in text
            assert state["contentTemplate"]["styleRevision"] == 2
            for paragraph in root.findall("./{*}body/{*}p"):
                if "163F8C" not in colors(paragraph):
                    continue
                spacing = paragraph.find("./{*}pPr/{*}spacing")
                assert spacing.get(ns + "line") == "520" and spacing.get(ns + "lineRule") == "exact"
        assert all(x in text for x in ("BookingService", "BookingRepository", "createBooking", "cancelBooking", "冲突", "发起人"))
        assert not any(x in text for x in ("类名示例", "方法示例", "简述系统", "参数及约束"))
    pdf = call(path + "preview.pdf", binary=True)
    assert pdf.startswith(b"%PDF-") and len(pdf) > 1000
    (folder / (version + ".pdf")).write_bytes(pdf)
    result = state["verification"]
    print(json.dumps(result, ensure_ascii=False), flush=True)
    assert result["nativeStyles"] and result["chapters"] == 3 and result["tables"] == 2 and result["pages"] > 0
    return result


def upload_check():
    source = (output / "V0.1.docx").read_bytes()
    template = call("/v1/word-content-templates/import?fileName=" + quote("会议室预约系统设计说明.docx"), source)
    outline = call(API + "/templates/" + template["templateId"] + "/outline")["sections"]
    assert len(outline) == 3
    pending = wait(call(API, {
        "documentType": "report", "templateMode": "edit", "templateId": template["templateId"],
        "targetId": outline[1]["id"], "referenceId": outline[0]["id"],
        "prompt": "类设计章表前的文字与概述重复。请删除类设计章表前的说明段落，只保留该章标题和完整的类设计表。"
    }), "pending")
    doc = API + "/" + pending["id"]
    original = call(doc + "/versions/V0.0/document.docx", binary=True)
    assert b64encode(sha256(original).digest()).decode() == pending["versions"][0]["sha256"]
    expected = []
    target = False
    for block in pending["blocks"]:
        if block.get("level"):
            target = block["id"] == outline[1]["id"]
        if not target or block.get("type") != "paragraph":
            expected.append(block)
    assert len(expected) < len(pending["blocks"])
    assert expected == pending["pending"]["blocks"]
    changed = wait(call(doc + "/actions", {"action": "apply", "proposalId": pending["pending"]["id"],
                   "expectedRevision": pending["revision"]}), "ready")
    assert changed["blocks"] == expected
    assert original == call(doc + "/versions/V0.0/document.docx", binary=True)
    selected = output / "uploaded"
    selected.mkdir(exist_ok=True)
    (selected / "V0.0.docx").write_bytes(original)
    check_version(changed, source, selected)
    print("PASS", base + "/?id=" + changed["id"])


def analysis_check():
    info = call("/v1/studio")
    assert info["runtime"] == "AgentScope" and info["model"]
    template = next(t["templateId"] for t in info["templates"] if t["kind"] == "analysis")
    prompt = ("分析线上商店两个月的经营表现。4 月访问 8,000 次、订单 320 笔、收入 48,000 元。"
              "5 月访问 10,000 次、订单 450 笔、收入 72,000 元。比较转化率、客单价和收入变化，给出有数据依据的建议，避免推断因果。")
    draft = wait(call(API, {"documentType": "report", "templateMode": "generate", "templateId": template,
                            "prompt": prompt}), "ready")
    path = API + "/" + draft["id"] + "/versions/" + draft["currentVersion"]
    word = call(path + "/document.docx", binary=True)
    (output / "analysis.docx").write_bytes(word)
    with ZipFile(BytesIO(word)) as doc:
        tree = ET.fromstring(doc.read("word/document.xml"))
        text = "".join(t.text or "" for t in tree.findall(".//{*}t")).replace(" ", "").replace(",", "")
        print(text)
        assert not re.search(r"(?:19|20)\d\d年|后台访问记录|订单系统", text)
        for value in ("48000", "72000", "150", "160", "4.5"):
            assert value in text
    assert draft["verification"]["tables"] == 1
    print("PASS", base + "/?id=" + draft["id"])


def inspect_delivery(state, source):
    version = state["currentVersion"]
    base_path = API + "/" + state["id"] + "/versions/" + version
    quality = call(base_path + "/quality")
    assert quality["status"] in ("ready", "review") and quality["version"] == version
    assert {c["key"] for c in quality["checks"]} == {"document", "layout", "business", "required", "requirements", "sources"}
    assert quality["sha256"] == state["versions"][-1]["sha256"]
    assert quality["pages"] == state["verification"]["pages"]
    assert not any("空白尾页" in message for message in quality["warnings"])
    trace = call(base_path + "/sources")
    assert len(trace["links"]) == quality["linkCount"]
    assert trace["sources"][0]["excerpt"].strip() == SOURCE
    assert trace["sources"][0]["sha256"] == state["sources"][0]["sha256"]
    by_id = {b["id"]: b for b in state["blocks"]}
    paragraphs = [b["text"] for b in state["blocks"] if b.get("type") == "paragraph" and len(b["text"]) >= 36]
    assert len(set(paragraphs)) == len(paragraphs), "Duplicated prose in sibling chapters"
    sources = {s["ref"]: s["excerpt"] for s in trace["sources"]}
    for item in trace["links"]:
        assert sources[item["source"]][item["start"]:item["end"]] == item["quote"]
        b = by_id[item["id"]]
        text = b["rows"][item["row"]][item["column"]] if "row" in item else b["text"]
        assert text == item["text"] and item["location"]["block"] == 1
        if item["kind"] == "citation":
            assert item["fragment"] in text and "NOT_OWNER" not in item["fragment"]
            assert "BookingService" not in item["fragment"] and "cancelBooking" not in item["fragment"]
            assert not any(term in item["fragment"] for term in ("取消确认信息", "会议室编号", "预约结束时间", "预约开始时间"))
    for name, result in [("quality", quality), ("sources", trace)]:
        (output / (version + "-" + name + ".json")).write_text(json.dumps(result, ensure_ascii=False, indent=2))
    print("CHECK", version, quality["status"], len(trace["links"]), "source locations", flush=True)
    check_version(state, source)
    return quality, trace


def chapter_check(initial, source, info):
    doc = API + "/" + initial["id"]
    first, _, target = [b["id"] for b in initial["blocks"] if b.get("level")]
    start = next(i for i, b in enumerate(initial["blocks"]) if b["id"] == target)
    before, links = inspect_delivery(initial, source)
    assert not any(re.search(r"(?:^|[，。])符合要求。?$", item.get("gap", ""))
                   for item in initial["verification"]["coverage"])
    prompt = ("重新生成本章的接口表，保留原表头与 createBooking、cancelBooking 两个方法，只返回一张表。"
              "依据预约规则和只读参考章，输入输出写具体。取消预约的异常处理中必须写明非发起人无权取消，并标注错误码 NOT_OWNER。"
              "错误码是本次新增的设计要求，不能把它当成参考资料的原话。")
    pending = wait(call(doc + "/actions", {"action": "regenerate", "expectedRevision": initial["revision"],
                   "targetId": target, "referenceId": first, "tableOnly": True, "prompt": prompt}), "pending")
    assert pending["blocks"] == initial["blocks"] and pending["versions"] == initial["versions"]
    assert pending["pending"]["targetId"] == target
    assert pending["pending"]["blocks"][:start+1] == initial["blocks"][:start+1]
    assert [b["type"] for b in pending["pending"]["blocks"][start+1:]] == ["table"]
    assert "NOT_OWNER" in json.dumps(pending["pending"]["blocks"][start+1:])
    assert pending["turns"][-1]["runtime"] == "AgentScope"
    assert any(step["tool"] == "重新生成章节" for step in pending["turns"][-1]["steps"])
    updated = wait(call(doc + "/actions", {"action": "apply", "proposalId": pending["pending"]["id"],
                   "expectedRevision": pending["revision"]}), "ready")
    assert updated["currentVersion"] == "V0.1" and updated["blocks"] == pending["pending"]["blocks"]
    after, new_links = inspect_delivery(updated, source)
    assert (output / "V0.0.docx").read_bytes() == call(doc + "/versions/V0.0/document.docx", binary=True)
    assert call(doc + "/versions/V0.0/sources") == links
    with ZipFile(output / "V0.1.docx") as word:
        assert b"NOT_OWNER" in word.read("word/document.xml")
    result = dict(model=info["model"], runtime=info["runtime"], id=initial["id"], versions=updated["versions"],
                  before=before, after=after, steps=pending["turns"][-1]["steps"], unchangedOtherChapters=True,
                  originalPreserved=True, linksBefore=len(links["links"]), linksAfter=len(new_links["links"]))
    (output / "result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
    assert any(link["kind"] == "citation" for link in links["links"])
    assert any(link["kind"] == "citation" and "row" in link and link["id"] == updated["blocks"][-1]["id"]
               for link in new_links["links"])
    print("PASS", updated["id"], "regeneration, source quotes and export review")


def run():
    if args.analysis_check:
        return analysis_check()
    if args.upload_check:
        return upload_check()
    info = call("/v1/studio")
    print(info["runtime"], info["model"], [(t["kind"], t["name"], t.get("sectionCount")) for t in info["templates"]])
    assert info["runtime"] == "AgentScope" and info["model"]
    template = next(t["templateId"] for t in info["templates"] if t["kind"] == "design")
    source = call("/v1/word-content-templates/" + template + "/source", binary=True)
    if args.resume:
        draft = call(API + "/" + str(args.resume))
    else:
        if args.visual_check:
            path = "/v1/word-content-templates/"
            copy = call(path + template + "/copy", {"name": "软件设计说明（可视化验收）"})
            template = copy["templateId"]
            path += template
            item = call(path)
            anchor = item["sections"][0]["sourceAnchor"]
            original = call(path + "/source", binary=True)
            call(path + "/paragraph-style", {"revision": 0, "anchor": anchor, "patch": {"keepNext": True}}, method="PUT")
            saved = call(path + "/paragraph-text", {"revision": 1, "sourceSha256": item["source"]["sha256"],
                         "paragraphEdits": {anchor: "1  预约设计概述"}}, method="PUT")
            assert saved["paragraphStyles"]["byAnchor"][anchor]["keepNext"]
            assert call(path + "/preview.pdf?revision=2", binary=True).startswith(b"%PDF")
            assert call(path + "/source", binary=True) == original
        material = call("/v1/report-agent/materials?filename=" + quote("会议室预约规则.txt"), SOURCE.encode())
        payload = {"documentType": "design", "templateMode": "generate", "templateId": template,
                   "materialIds": [material["id"]], "prompt": PROMPT}
        if args.visual_check and not args.chapter_check:
            payload["prompt"] += "第二章和第三章只填表，省去表格之外的说明。"
        if args.style_check:
            rules = call("/v1/word-style-templates/SRS")["rules"]
            rules["heading1"]["color"]["value"] = "#163F8C"
            rules["heading1"]["size"]["value"] = "三号"
            rules["heading1"]["bold"]["value"] = True
            rules["tableHeader"]["color"]["value"] = "#175A71"
            if args.visual_check:
                rules["heading1"]["lineSpacing"] = {"value": {"mode": "固定值", "valuePt": 26},
                                                     "enabled": True, "severity": "提示"}
                assert call("/v1/word-style-templates/SRS/preview.pdf", {"rules": rules}, binary=True).startswith(b"%PDF")
            style = call("/v1/word-style-templates", {"name": "会议室评审版", "rules": rules, "sourceTemplateId": "SRS"})
            payload["styleTemplateId"] = style["id"]
            assert call("/v1/report-agent/materials/" + material["id"])["excerpt"].strip() == SOURCE
        if args.chapter_check:
            payload["prompt"] += "概述必须写明时段不得重叠、创建成功及冲突时的返回内容、取消权限。第二、三章仅填写各自样表，方法名简短。"
            preview = call(API + "/preflight", dict(payload))
            assert preview["ready"] and preview["tableCount"] == 2
            payload.update(templateRevision=preview["templateRevision"], styleTemplateRevision=preview["styleTemplateRevision"])
        draft = call(API, payload)
    initial = wait(draft, "ready")
    if args.chapter_check:
        return chapter_check(initial, source, info)
    doc = API + "/" + initial["id"]
    result = check_version(initial, source)
    assert any(item.get("quote") for item in result["coverage"])
    first, second, _ = [b["id"] for b in initial["blocks"] if b.get("level")]
    pending = wait(call(doc + "/turns", {"expectedRevision": initial["revision"], "targetId": first,
                   "agentMode": True, "prompt": EDIT}), "pending")
    assert pending["blocks"] == initial["blocks"] and pending["pending"]["changes"]
    updated = wait(call(doc + "/actions", {"action": "apply", "proposalId": pending["pending"]["id"],
                   "expectedRevision": pending["revision"]}), "ready")
    assert updated["currentVersion"] != initial["currentVersion"]

    def rest(state):
        blocks = state["blocks"]
        return blocks[next(i for i, b in enumerate(blocks) if b["id"] == second):]

    assert rest(updated) == rest(initial) and initial["blocks"] != updated["blocks"]
    new = check_version(updated, source)
    proof = dict(model=info["model"], runtime=info["runtime"], id=initial["id"], versions=updated["versions"],
                 before=result, after=new, unchangedRemainingChapters=True)
    if args.style_check:
        proof.update(style=updated["contentTemplate"], sources=updated["sources"])
    (output / "result.json").write_text(json.dumps(proof, ensure_ascii=False, indent=2))
    print("PASS", base + "/?id=" + updated["id"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18149)
    parser.add_argument("--analysis-check", action="store_true", help="verify prompt-only generation and numeric evidence")
    parser.add_argument("--upload-check", action="store_true", help="upload the generated demo V0.1 and verify scoped deletion")
    parser.add_argument("--style-check", action="store_true", help="create a custom style and verify both exports")
    parser.add_argument("--chapter-check", action="store_true", help="verify chapter regeneration, source quotes and downloads")
    parser.add_argument("--visual-check", action="store_true", help="edit both templates before the live style check")
    parser.add_argument("--resume", type=str, help="existing synthetic first draft UUID")
    parser.add_argument("--output", type=Path, default=Path(".report-studio/acceptance"))
    args = parser.parse_args()
    if args.visual_check or args.chapter_check:
        args.style_check = True
    base = "http://127.0.0.1:" + str(args.port)
    output = args.output
    output.mkdir(exist_ok=True, parents=True)
    run()
