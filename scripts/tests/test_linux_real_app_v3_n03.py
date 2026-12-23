"""N03 fixed-contract and adversarial request-correlation unit probes.

These are NOT actual SSH/Registry integration evidence. CI independently
reopens each real five-variant native receipt and mutates it after the Docker
product run, covering same-owner cleanup and source binding.
"""
from __future__ import annotations

import copy
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import linux_real_app_v3_evidence as evidence
import linux_real_app_v3_n03_oracle as n03
from test_linux_desktop_v3_wire import F as WIRE_VECTORS, inputs as wire_inputs
from test_linux_real_app_v3_n01_oracle import insert_owner_stop_request, specimen


class N03CaptureEpochTests(unittest.TestCase):
    def setUp(self):
        receipt, _ = specimen()
        self.native = receipt["native"]
        self.native["variant"] = "scope_changed"
        self.env = receipt["environment"]
        self.owner = receipt["owner"]

    def verify_phase(self):
        phase, = n03.capture_epochs(self.native, self.env)
        return n03.phase_no_launch(self.native, self.env, self.owner, phase,
                                   self.native["catalog"])

    def test_stop_diagnostic_is_optional_and_retained(self):
        self.assertNotIn("owner_stop_requested", self.verify_phase())
        diagnostic = insert_owner_stop_request(self.native)
        self.assertEqual(self.verify_phase()["owner_stop_requested"], [diagnostic])

    def test_old_catalog_accepts_one_stop_diagnostic_per_capture(self):
        self.native["variant"] = "old_catalog"
        first = insert_owner_stop_request(self.native)
        events = self.native["trace"]["events"]
        created = copy.deepcopy(events[0])
        data = created["data"]
        data["context"]["session"] = "2"
        context = n03.b1.Context.parse(evidence.canonical(data["context"]))
        capture = created["capture"]
        capture.update(session="2", io_generation="2", scope=context.scope(),
                       context_digest=context.sha256())
        capture["capture_id"] = n03.b1.digest({
            "context": context.record(), "pins": data["pins"],
            "sources": data["compiled_source_hashes"],
            "inspect_request": capture["inspect_request"],
            "generation": capture["io_generation"],
        })
        second = {**first, "capture": copy.deepcopy(capture),
                  "data": {"trigger": "launch_mailbox_closed", "in_flight": "heartbeat"}}
        created["sequence"] = str(len(events) + 1)
        second["sequence"] = str(len(events) + 2)
        events.extend((created, second))
        phases = n03.capture_epochs(self.native, self.env)
        self.assertEqual([phase["events"] for phase in phases], [events[:-2], [created, second]])

    def test_invalid_stop_diagnostic_is_rejected_by_capture_reader(self):
        diagnostic = insert_owner_stop_request(self.native)
        diagnostic["data"]["trigger"] = "unexpected"
        with self.assertRaisesRegex(evidence.EvidenceError, "I6_TRACE_INVALID"):
            n03.capture_epochs(self.native, self.env)
        diagnostic["data"]["trigger"] = "cancellation_token"
        insert_owner_stop_request(self.native)
        with self.assertRaisesRegex(evidence.EvidenceError, "I6_TRACE_INVALID"):
            n03.capture_epochs(self.native, self.env)

    def test_launch_transport_validates_optional_stop_diagnostic(self):
        binding, expected = wire_inputs()
        context, pins = binding.context, binding.pins
        sources = expected.record()["source_hashes"]
        initial = {"context": context.record(), "pins": pins.record(),
                   "compiled_source_hashes": sources}
        capture_id = n03.b1.digest({"context": context.record(), "pins": pins.record(),
                                   "sources": sources, "inspect_request": "31", "generation": "1"})
        capture = {"session": context.record()["session"], "nonce": context.record()["nonce"],
                   "scope": context.scope(), "context_digest": context.sha256(),
                   "capture_id": capture_id, "inspect_request": "31", "io_generation": "1"}
        records = {row["id"]: json.loads(row["raw"]) for row in WIRE_VECTORS["records"]
                   if row["id"] in {"prepared", "catalog", "started", "stopped"}}
        rows = [("capture_created", initial), ("protocol_event", {"record": records["prepared"]})]
        for request, (action, response) in enumerate(
                (("inspect", "catalog"), ("start", "started"), ("stop", "stopped")), 1):
            record = dict(records[response], sequence=str(request + 1), request_sequence=str(request))
            rows.extend((("control_send_attempt", {"action": action}),
                         ("protocol_event", {"record": record})))
        events = [dict(sequence=str(i), kind=kind, capture=copy.deepcopy(capture), data=data)
                  for i, (kind, data) in enumerate(rows, 1)]
        native = dict(run_id="a" * 32, runtime="1", start_count=1, observations=[],
                      compiled_source_hashes=sources, trace={"events": events, "overflow": False})
        native["owner_id"] = evidence.sha(f"{native['run_id']}:1:{capture_id}".encode("ascii"))[:32]
        env = {"app": {"uid": context.record()["uid"]}, "before": {"pins": pins.record()}}
        app_id = records["started"]["event"]["payload"]["selection"]["app_id"]
        variant = next(key for key, value in n03.n02.CASES.items() if value == app_id)

        historical, *_ = n03.n02.transport(native, env, variant)
        self.assertNotIn("owner_stop_requested", historical)
        diagnostic = insert_owner_stop_request(native)
        indexed, *_ = n03.n02.transport(native, env, variant)
        self.assertEqual(indexed["owner_stop_requested"], [(int(diagnostic["sequence"]), diagnostic)])
        diagnostic["data"]["in_flight"] = "unexpected"
        with self.assertRaisesRegex(evidence.EvidenceError, "I6_TRACE_INVALID"):
            n03.n02.transport(native, env, variant)

    def test_stop_diagnostic_does_not_replace_stop_ack_or_cleanup(self):
        insert_owner_stop_request(self.native)
        events = self.native["trace"]["events"]
        stopped = next(event["data"]["record"] for event in events
                       if event["kind"] == "protocol_event"
                       and event["data"]["record"]["event"]["type"] == "stopped")
        stopped["request_sequence"] = "1"
        with self.assertRaises(ValueError):
            self.verify_phase()
        stopped["request_sequence"] = "2"
        cleanup = next(event["data"] for event in events
                       if event["kind"] == "remote_cleanup_observed")
        cleanup["channel_complete"] = False
        with self.assertRaisesRegex(evidence.EvidenceError, "I6_N03_CLEANUP_UNPROVEN"):
            self.verify_phase()


class N03RequestCorrelationTests(unittest.TestCase):
    def setUp(self):
        self.old = {"scope":"a" * 64,"revision":"b" * 64,"app_id":"gtk3-desktop"}
        self.new = {"scope":"c" * 64,"revision":"b" * 64,"app_id":"gtk3-desktop"}

    def fixture(self, variant):
        request, expected, immediate = n03.EXPECTED[variant]
        if variant == "old_catalog":
            phases = [{"capture":{"session":"3"},"selection":self.old},
                      {"capture":{"session":"4"},"selection":self.new}]
            selected = self.old
        else:
            phases = [{"capture":{"session":"4"},"selection":self.old}]
            selected = copy.deepcopy(self.old)
            if variant == "unknown_app_id":
                selected["app_id"] = "malicious-unregistered"
            if variant == "scope_changed":
                selected["scope"] = "c" * 64
            if variant == "revision_changed":
                selected["revision"] = "c" * 64
        rows = {
            "n03_launch_submitted": [(1, {"data":{
                "variant":variant,"request_id":request,"session":"4","selection":selected}})],
            "n03_registry_return": [(2, {"data":{
                "request_id":request,"status":immediate}})],
            "n03_rejection_observed": [(4, {"data":{
                "request_id":request,"status":expected,
                "completion":None if variant == "unknown_app_id" else expected}})],
            "n03_rejection_boundary": [(5, {"data":{
                "request_id":request,
                "app":{"state":"running"} if variant == "double_launch" else None,
                "pending_targets":0,"sdk_bindings":0,"render_targets":[],
                "origin_retired":False,"launch_request":"32" if variant == "double_launch" else None,
                "start_attempted":False,"presentation":"pending"}})],
            "command_complete": [] if variant == "unknown_app_id"
                else [(3, {"data":{"request_id":request,"status":expected}})],
        }
        return rows, phases

    def test_fixed_manifest_counts_and_variants(self):
        manifest = evidence.load_manifest()
        self.assertEqual(len(manifest["cases"]), 87)
        self.assertEqual(len({r["case_id"] for r in manifest["cases"]}), 28)
        self.assertEqual(sum(map(lambda r: len(r["assertions"]), manifest["cases"])), 533)
        self.assertEqual(list(n03.EXPECTED), list(n03.ASSERTIONS))
        self.assertEqual(len(n03.EXPECTED), 5)
        self.assertEqual(sum(map(len, n03.ASSERTIONS.values())), 35)
        self.assertTrue(all(len(a) == 7 for a in n03.ASSERTIONS.values()))
        for case in n03.ASSERTIONS.values():
            self.assertIn("journal_finalized", case)
            self.assertIn("registry_destroy_accepted", case)

    def test_valid_refusal_records_are_distinguished_from_queue_acceptance(self):
        for variant in n03.EXPECTED:
            with self.subTest(variant=variant):
                seen, phases = self.fixture(variant)
                n03.request_and_status({}, seen, phases, variant)

    def test_wrong_parser_status_rejected(self):
        seen, phases = self.fixture("unknown_app_id")
        seen["n03_rejection_observed"][0][1]["data"]["status"] = "NOT_READY"
        with self.assertRaises(ValueError):
            n03.request_and_status({}, seen, phases, "unknown_app_id")

    def test_changed_revision_queue_acceptance_is_not_completion(self):
        for variant in ("scope_changed", "revision_changed", "old_catalog"):
            with self.subTest(variant=variant):
                seen, phases = self.fixture(variant)
                seen["command_complete"][0][1]["data"]["status"] = "ACCEPTED"
                with self.assertRaises(ValueError):
                    n03.request_and_status({}, seen, phases, variant)

    def test_reused_other_request_status_cannot_pass(self):
        seen, phases = self.fixture("scope_changed")
        seen["command_complete"][0][1]["data"]["request_id"] = "90"
        with self.assertRaises(ValueError):
            n03.request_and_status({}, seen, phases, "scope_changed")

    def test_local_allocation_must_remain_absent_for_failed_admission(self):
        for variant in ("unknown_app_id", "scope_changed", "revision_changed", "old_catalog"):
            with self.subTest(variant=variant):
                seen, phases = self.fixture(variant)
                seen["n03_rejection_boundary"][0][1]["data"]["app"] = {"state":"running"}
                with self.assertRaises(ValueError):
                    n03.request_and_status({}, seen, phases, variant)

    def test_old_catalog_is_real_prior_selection(self):
        seen, phases = self.fixture("old_catalog")
        seen["n03_launch_submitted"][0][1]["data"]["selection"] = self.new
        with self.assertRaises(ValueError):
            n03.request_and_status({}, seen, phases, "old_catalog")

    def test_live_double_launch_census_cannot_report_negative_resources(self):
        # The first launch may have allocations, but -1 is never a valid
        # product count and must not survive mutation revalidation.
        for field in ("pending_targets", "sdk_bindings"):
            with self.subTest(field=field):
                seen, phases = self.fixture("double_launch")
                seen["n03_rejection_boundary"][0][1]["data"][field] = -1
                with self.assertRaises(ValueError):
                    n03.request_and_status({}, seen, phases, "double_launch")

    def test_busy_is_second_live_request_not_success_of_first(self):
        seen, phases = self.fixture("double_launch")
        seen["n03_rejection_observed"][0][1]["data"]["status"] = "ACCEPTED"
        with self.assertRaises(ValueError):
            n03.request_and_status({}, seen, phases, "double_launch")
        seen, phases = self.fixture("double_launch")
        seen["n03_launch_submitted"][0][1]["data"]["request_id"] = "32"
        with self.assertRaises(ValueError):
            n03.request_and_status({}, seen, phases, "double_launch")

    def test_external_disposal_is_not_a_native_product_result(self):
        source = {"commit":"1" * 40,"tree_sha256":"2" * 64,
                  "dirty":False,"build_features":[],"pr_head":None}
        report = evidence.incomplete_report(source, run_id="a" * 32)
        self.assertFalse(report["host_v3_acceptance_passed"])
        for case in report["cases"]:
            if case["case_id"] == "N03":
                self.assertEqual(case["status"], "not_run")
                self.assertEqual(case["cleanup"]["environment_disposal"], "not_yet")


if __name__ == "__main__":
    unittest.main()
