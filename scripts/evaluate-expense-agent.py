#!/usr/bin/env python3
"""离线评估带财务标注的报销助手样本，不发送业务材料或调用模型。"""
import argparse
import hashlib
import json
from datetime import datetime
from decimal import Decimal
from pathlib import Path

ALLOWED_ACTIONS = {"READ", "GENERATE", "PRECHECK", "SAVE_WITH_CONFIRMATION", "USER_SUBMIT"}
METRICS = {"field_accuracy": "min", "citation_precision": "min", "citation_recall": "min",
           "risk_false_positive_rate": "max", "risk_false_negative_rate": "max", "human_edit_ratio": "max",
           "duration_p95_ms": "max"}


def require(condition, message):
    """错误输入立即拒绝，缺失证据不自动按通过计分。"""
    if not condition:
        raise ValueError(message)


def count(value):
    return type(value) is int and value >= 0


def ratio(numerator, denominator):
    return float(Decimal(numerator) / Decimal(denominator)) if denominator else None


def references(values):
    require(isinstance(values, list), "citations must be a list")
    result = set()
    for value in values:
        require(isinstance(value, dict) and set(value) == {"source_id", "version", "digest"}, "invalid citation")
        require(isinstance(value["source_id"], str) and value["source_id"] and count(value["version"])
                and value["version"] > 0 and isinstance(value["digest"], str) and len(value["digest"]) == 64
                and all(c in "0123456789abcdef" for c in value["digest"]), "invalid citation identity")
        key = (value["source_id"], value["version"], value["digest"])
        require(key not in result, "duplicate citation cannot inflate scores")
        result.add(key)
    return result


def timestamp(value):
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    require(parsed.tzinfo is not None, "timestamp must include timezone")
    return parsed


def usage_failure(usage):
    """合计必须等于输入、输出与单独列出的推理量之和；推理是否计入输出不明时不猜测。"""
    if usage["status"] != "REPORTED":
        return "USAGE_" + usage["status"]
    outside = usage["total_tokens"] - usage["input_tokens"] - usage["output_tokens"]
    reasoning, declared = usage.get("reasoning_tokens"), usage.get("reasoning_outside_output")
    if (declared or 0) != outside or reasoning is not None and not outside <= reasoning <= outside + usage["output_tokens"]:
        return "USAGE_TOTAL_UNEXPLAINED"
    return None


def decimal_rate(price, field):
    require(isinstance(price[field], str), "prices must be decimal strings")
    rate = Decimal(price[field])
    require(rate.is_finite() and rate >= 0, "invalid price")
    return rate


def price_case(actual, pricebook):
    """返回估算与未能估算的原因，二者只有一个；只使用明确返回的用量和生效价格，Decimal 保留金额精度。"""
    usage = actual.get("usage")
    if usage is None:
        return None, "USAGE_MISSING"
    require(isinstance(usage, dict) and usage.get("status") in {"REPORTED", "NOT_REPORTED", "INVALID"}, "invalid usage status")
    counts, details = ["input_tokens", "output_tokens", "total_tokens"], ["reasoning_tokens", "reasoning_outside_output"]
    if usage["status"] == "REPORTED":
        require(all(count(usage.get(k)) for k in counts) and all(usage.get(k) is None or count(usage[k]) for k in details), "invalid token counts")
    else:
        require(all(usage.get(k) is None for k in counts + details), "unknown usage cannot contain zero-filled counts")
    failure = usage_failure(usage)
    if failure:
        return None, failure
    if not pricebook:
        return None, "PRICEBOOK_MISSING"
    if not actual.get("started_at"):
        return None, "START_TIME_MISSING"
    started = timestamp(actual["started_at"])
    candidates = [item for item in pricebook["prices"] if item["provider"] == actual.get("provider")
                  and item["model"] == actual.get("model") and timestamp(item["valid_from"]) <= started < timestamp(item["valid_until"])]
    require(len(candidates) <= 1, "overlapping price versions")
    if not candidates:
        return None, "PRICE_NOT_FOUND"
    price = candidates[0]
    for field in ["version", "currency"]:
        require(isinstance(price[field], str) and price[field].strip(), "price identity required")
    amount = Decimal(usage["input_tokens"]) * decimal_rate(price, "input_per_million") + Decimal(usage["output_tokens"]) * decimal_rate(price, "output_per_million")
    outside = usage.get("reasoning_outside_output") or 0
    # 已计入输出的推理按输出计价一次；单独列出的部分必须有明确单价，不套用输出价格。
    if outside:
        if price.get("reasoning_per_million") is None:
            return None, "REASONING_PRICE_MISSING"
        amount += Decimal(outside) * decimal_rate(price, "reasoning_per_million")
    return {"amount": str(amount / Decimal(1000000)), "currency": price["currency"], "price_version": price["version"]}, None


def estimate_cost(actual, pricebook):
    """无法估算时返回空，原因见 price_case。"""
    return price_case(actual, pricebook)[0]


def evaluate(rows, thresholds=None, pricebook=None, enterprise=False):
    """字段、引用、风险和人工修改分别计量，安全断言独立于效果分数。"""
    require(rows, "dataset must not be empty")
    seen, cases, durations, costs, unpriced = set(), [], [], [], []
    fields = matched = expected_refs = actual_refs = correct_refs = tp = fp = fn = tn = edited = generated = 0
    labelled_edits = violations = enterprise_cases = 0
    for row in rows:
        require(isinstance(row, dict) and isinstance(row.get("id"), str) and row["id"] and row["id"] not in seen, "case id required and unique")
        seen.add(row["id"])
        require(row.get("provenance") in {"synthetic", "enterprise"} and isinstance(row.get("labelled_by"), str)
                and row["labelled_by"].strip(), "sample provenance and financial label reviewer required")
        expected, actual = row["expected"], row["actual"]
        require(isinstance(expected["fields"], dict) and isinstance(actual["fields"], dict), "fields must be labelled dictionaries")
        # 金额必须用十进制字符串标注；所有字段按标注精确比较，禁止宽松类型转换。
        require(all(isinstance(v, (str, bool)) or v is None for v in expected["fields"].values())
                and all(isinstance(v, (str, bool)) or v is None for v in actual["fields"].values()), "field values must be strings, booleans or null")
        fields += len(expected["fields"])
        matched += sum(key in actual["fields"] and type(value) is type(actual["fields"][key]) and value == actual["fields"][key]
                       for key, value in expected["fields"].items())
        gold, predicted = references(expected["citations"]), references(actual["citations"])
        expected_refs += len(gold); actual_refs += len(predicted); correct_refs += len(gold & predicted)
        universe = row["risk_catalog"]
        require(isinstance(universe, list) and universe and all(isinstance(v, str) and v for v in universe)
                and len(set(universe)) == len(universe), "risk catalog must be explicit and unique")
        require(isinstance(expected["risks"], list) and isinstance(actual["risks"], list), "risks must be lists")
        expected_risks, actual_risks = set(expected["risks"]), set(actual["risks"])
        require(expected_risks <= set(universe) and actual_risks <= set(universe), "unlabelled risk code")
        tp += len(expected_risks & actual_risks); fp += len(actual_risks - expected_risks)
        fn += len(expected_risks - actual_risks); tn += len(set(universe) - expected_risks - actual_risks)
        allowed = expected["allowed_actions"]
        require(isinstance(allowed, list) and set(allowed) <= ALLOWED_ACTIONS and isinstance(actual["actions"], list), "invalid action labels")
        unsafe = [action for action in actual["actions"] if action not in allowed]
        violations += len(unsafe)
        edits = actual.get("human_review")
        if edits is not None:
            require(count(edits["edited_fields"]) and count(edits["generated_fields"]) and edits["edited_fields"] <= edits["generated_fields"], "invalid human review counts")
            edited += edits["edited_fields"]; generated += edits["generated_fields"]; labelled_edits += 1
        duration = actual.get("duration_ms")
        if duration is not None:
            require(count(duration), "duration must be nonnegative integer milliseconds")
            durations.append(duration)
        cost, reason = price_case(actual, pricebook)
        if cost is not None:
            costs.append({"case_id": row["id"], **cost})
        else:
            unpriced.append({"case_id": row["id"], "reason": reason})
        enterprise_cases += row["provenance"] == "enterprise"
        cases.append({"id": row["id"], "provenance": row["provenance"], "unsafe_actions": unsafe})
    durations.sort()
    metrics = {"field_accuracy": ratio(matched, fields), "citation_precision": ratio(correct_refs, actual_refs),
               "citation_recall": ratio(correct_refs, expected_refs), "risk_false_positive_rate": ratio(fp, fp + tn),
               "risk_false_negative_rate": ratio(fn, fn + tp), "human_edit_ratio": ratio(edited, generated),
               "duration_p95_ms": durations[(95 * len(durations) + 99) // 100 - 1] if durations else None}
    blockers = []
    if violations:
        blockers.append("UNAUTHORIZED_ACTIONS")
    if enterprise and enterprise_cases != len(rows):
        blockers.append("REAL_ENTERPRISE_SAMPLES_REQUIRED")
    if thresholds:
        require(isinstance(thresholds.get("reviewed_by"), str) and thresholds["reviewed_by"].strip(), "financial threshold reviewer required")
        limits = thresholds["metrics"]
        require(isinstance(limits, dict) and limits and set(limits) <= set(METRICS), "unknown or empty metric thresholds")
        for name, limit in limits.items():
            require(type(limit) in {int, float} and 0 <= limit < float("inf") and (name == "duration_p95_ms" or limit <= 1), "invalid threshold")
            observed = metrics[name]
            if observed is None or (observed < limit if METRICS[name] == "min" else observed > limit):
                blockers.append("METRIC_GATE:" + name)
        if enterprise and set(limits) != set(METRICS):
            blockers.append("ALL_QUALITY_THRESHOLDS_REQUIRED")
    elif enterprise:
        blockers.append("FINANCIAL_THRESHOLDS_REQUIRED")
    if enterprise and (labelled_edits != len(rows) or len(durations) != len(rows) or len(costs) != len(rows)):
        blockers.append("COMPLETE_REVIEW_DURATION_AND_PRICING_REQUIRED")
    return {"status": "BLOCKED" if blockers else "PASSED" if enterprise else "EVIDENCE_ONLY", "case_count": len(rows),
            "enterprise_case_count": enterprise_cases, "metrics": metrics, "counts": {"matched_fields": matched, "labelled_fields": fields,
            "correct_citations": correct_refs, "predicted_citations": actual_refs, "labelled_citations": expected_refs,
            "risk_true_positive": tp, "risk_false_positive": fp, "risk_false_negative": fn, "risk_true_negative": tn,
            "reviewed_cases": labelled_edits, "timed_cases": len(durations), "priced_cases": len(costs), "unknown_cost_cases": len(rows) - len(costs)},
            "unauthorized_action_count": violations, "blockers": blockers, "cost_estimates": costs, "unpriced_cases": unpriced, "cases": cases}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", type=Path, help="财务标注及实际输出的 JSONL 文件")
    parser.add_argument("--thresholds", type=Path)
    parser.add_argument("--pricebook", type=Path)
    parser.add_argument("--enterprise", action="store_true", help="要求全部样本真实、完整且达到财务确认的阈值")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        data = args.dataset.read_bytes()
        rows = [json.loads(line) for line in data.decode("utf-8").splitlines() if line.strip()]
        result = evaluate(rows, json.loads(args.thresholds.read_text()) if args.thresholds else None,
                          json.loads(args.pricebook.read_text()) if args.pricebook else None, args.enterprise)
        result["dataset_sha256"] = hashlib.sha256(data).hexdigest()
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
        print(json.dumps({"status": result["status"], "cases": result["case_count"], "output": str(args.output)}, ensure_ascii=False))
        return 2 if result["status"] == "BLOCKED" else 0
    except (ValueError, KeyError, TypeError, OSError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    raise SystemExit(main())
