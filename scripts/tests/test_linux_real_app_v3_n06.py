"""N06 contract and hostile evidence tests. Not a claim of live GUI coverage."""
from __future__ import annotations
import copy
import os
import sys
import tempfile
from pathlib import Path
import unittest

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import linux_real_app_v3_evidence as evidence
import linux_real_app_v3_n05_files as n05
import linux_real_app_v3_n06_files as files
import linux_real_app_v3_n06_oracle as n06
import linux_real_app_v3_n06_ci as ci
from linux_real_app_v3_n06 import VERSIONS


class N06NaturalCloseHeartbeatRaceTests(unittest.TestCase):
    @staticmethod
    def _event(sequence,request_sequence,event_type,payload=None):
        return {"kind":"protocol_event","data":{"record":{
            "sequence":str(sequence),"request_sequence":str(request_sequence),
            "event":{"type":event_type,"payload":payload or {}}}}}

    @staticmethod
    def _send(action):
        return {"kind":"control_send_attempt","data":{"action":action}}

    def _base(self,final_action="heartbeat"):
        rows=[self._event(1,0,"prepared")]
        actions=["inspect","heartbeat","heartbeat","start"]
        responses=[("catalog",1),("heartbeat",2),("heartbeat",3),("started",4)]
        wire_sequence=2
        for action,(event_type,request) in zip(actions,responses):
            rows.extend((self._send(action),self._event(wire_sequence,request,event_type)))
            wire_sequence+=1
        rows.extend((self._send(final_action),self._event(wire_sequence,4,"stopped",{
            "reason":"process_exited","process_complete":True,"pipes_eof":True,
            "remote_cleaned":True,"receipt_written":True})))
        return rows

    @staticmethod
    def _validate(rows):
        return n06.validate_n06_natural_close_control(rows,allow_heartbeat=True)

    def test_shared_validation_defaults_to_stop_only(self):
        with self.assertRaisesRegex(ValueError,"I6_N06_CLOSE_CONTROL_SEQUENCE"):
            n06.validate_n06_natural_close_control(self._base())
        self.assertTrue(n06.validate_n06_natural_close_control(self._base("stop")))

    def test_product_replays_heartbeat_ack_against_capture(self):
        # Use frozen B2 records. Only the outer environment, transport
        # extraction and N02 product verdict are outside this unit test.
        import json
        from unittest.mock import patch

        b1=n06.n02.b1
        fixtures=Path(__file__).parent/"fixtures"
        def records(name):
            data=json.loads((fixtures/f"linux-desktop-v3-{name}.json").read_bytes())
            return {row["id"]:json.loads(row["raw"]) for row in data["records"]
                    if row["id"] in ("context","pins","prepared","catalog",
                                     "started","heartbeat","stopped")}
        contract=records("contract")
        context=b1.Context.parse(evidence.canonical(contract["context"]))
        pins=b1.Pins.parse(evidence.canonical(contract["pins"]))
        wire=records("wire")
        selection=b1.Selection.parse(evidence.canonical(
            wire["started"]["event"]["payload"]["selection"]))
        rows=self._base()
        rows[-2:-2]=[self._send("heartbeat"),self._event(6,5,"heartbeat")]
        rows[-1]["data"]["record"].update(sequence="7",request_sequence="5")
        for item in rows:
            if item["kind"]!="protocol_event":
                continue
            old=item["data"]["record"]
            kind=old["event"]["type"]
            record=copy.deepcopy(wire[kind])
            for field in ("sequence","request_sequence"):
                record[field]=old[field]
            payload=record["event"]["payload"]
            if kind=="heartbeat":
                payload["phase"]="started" if record["sequence"]=="6" else "catalog"
            if kind=="stopped":
                payload["reason"]="process_exited"
            item["data"]["record"]=record
        rows.append(dict(kind="finalizer_published",sequence=str(len(rows)+1)))
        end=len(rows)
        observed=n06.n02.ordinal_events([
            dict(kind=k,sequence=str(i),transport_sequence=str(pos))
            for i,(k,pos) in enumerate((
                ("n06_close_intent",end-3),("n06_main_destroyed",end-2),
                ("n06_app_exit",end-1),("origin_retired",end),
                ("runtime_stop_requested",end)),1)],limit=128)

        def check(events):
            native=dict(n05={},n06={"app_exit":{"app_error":None}},
                        readback={"target":{}},sdk_observations=[],
                        run_id="r",owner_id="o",source_sha256="s",
                        last_snapshot={"runtime":{"app":{"error":None}}},
                        trace={"events":events})
            index=n06.n02.ordinal_events(
                [dict(row,sequence=str(i)) for i,row in enumerate(events,1)],limit=128)
            binding=(index,{},context,pins,selection)
            verdict=dict(status="pass",verified_assertions=list(n06.n02.ASSERTIONS))
            with (patch.object(n06.n01,"_environment"),
                 patch.object(n06.n02,"transport",return_value=binding),
                 patch.object(n06.n02,"verify",return_value=verdict)):
                return n06.verify_product(native,{},None,observed,"close_confirm")

        self.assertTrue(check(rows))
        for index,field in ((-4,"session"),(-4,"scope"),(-4,"phase"),
                            (-2,"session"),(-2,"scope")):
            with self.subTest(index=index,field=field):
                changed=copy.deepcopy(rows)
                record=changed[index]["data"]["record"]
                if field=="session":
                    record["context"]["session"]=str(int(record["context"]["session"])+1)
                elif field=="scope":
                    record["scope"]="0"*64 if record["scope"]!="0"*64 else "1"*64
                else:
                    record["event"]["payload"]["phase"]="catalog"
                with self.assertRaises(b1.ContractError):
                    check(changed)

    def test_accepts_unanswered_heartbeat_terminal_and_regular_stop(self):
        self.assertTrue(self._validate(self._base()))
        stopped=self._base("stop")
        self.assertTrue(self._validate(stopped))

    def test_accepts_only_the_last_acknowledged_request_number(self):
        for request in ("2","3","5"):
            with self.subTest(request=request), self.assertRaises(ValueError):
                rows=self._base()
                rows[-1]["data"]["record"]["request_sequence"]=request
                self._validate(rows)

    def test_rejects_wrong_reason_and_incomplete_recovery(self):
        for change in ({"reason":"lease_expired"},{"receipt_written":False},
                       {"pipes_eof":False},{"remote_cleaned":False},
                       {"process_complete":False},{"reason":"stop"}):
            bad=self._base()
            bad[-1]["data"]["record"]["event"]["payload"].update(change)
            with self.assertRaises(ValueError):
                self._validate(bad)
        bad=self._base()+[self._send("heartbeat")]
        with self.assertRaises(ValueError):
            self._validate(bad)

    def test_rejects_start_without_started(self):
        # After ACK 3, start is sent but no started response arrives.
        for req in ("3","4"):
            rows=self._base()
            del rows[-3:-1]
            rows[-1]["data"]["record"].update(sequence="5",request_sequence=req)
            with self.subTest(req=req), self.assertRaises(ValueError):
                self._validate(rows)

    def test_rejects_no_start_and_terminal_followed_by_late_ack(self):
        rows=self._base()
        del rows[-4:-2]
        rows[-1]["data"]["record"].update(sequence="5",request_sequence="3")
        with self.assertRaises(ValueError):
            self._validate(rows)
        with self.assertRaises(ValueError):
            self._validate(self._base()+[self._event(7,5,"heartbeat")])

    def test_rejects_duplicate_terminal_and_wire_sequence_gap(self):
        events=self._base()
        duplicate=copy.deepcopy(events[-1])
        duplicate["data"]["record"]["sequence"]="7"
        with self.assertRaises(ValueError):
            self._validate(events+[duplicate])
        events[-1]["data"]["record"]["sequence"]="7"
        with self.assertRaises(ValueError):
            self._validate(events)

    def test_terminal_order_rejects_missing_or_misordered_trace_positions(self):
        for action in ("heartbeat","stop"):
            events=self._base(action)
            native={"trace":{"events":events}}
            end=len(events)
            rows=[dict(kind=kind,sequence=str(i),transport_sequence=str(pos))
                  for i,(kind,pos) in enumerate((
                      ("n06_close_intent",end-2),("n06_main_destroyed",end-1),
                      ("n06_app_exit",end),("origin_retired",end)),1)]

            def check(observations):
                observed=n06.n02.ordinal_events(observations,limit=128)
                return n06.verify_natural_close_terminal(native,observed)

            self.assertTrue(check(rows))
            # Preserve monotonic observations, changing only retirement
            # across the terminal boundary after a Host-observed app exit.
            early=copy.deepcopy(rows)
            early[2]["transport_sequence"]=str(end-1)
            self.assertTrue(check(early))
            early[3]["transport_sequence"]=str(end-1)
            with self.assertRaises(ValueError):
                check(early)
            for index,pos in ((0,end-1),(0,end),(1,0),(2,end-2),
                              (3,end-1),(3,end+1),(3,None)):
                with self.subTest(action=action,index=index,pos=pos):
                    changed=copy.deepcopy(rows)
                    changed[index]["transport_sequence"]=str(pos) if pos else pos
                    with self.assertRaises(ValueError):
                        check(changed)

    def test_stop_in_flight_preserves_natural_close_contract(self):
        rows = self._base('stop')
        self.assertTrue(self._validate(rows))

        for request in ('5', '3', '6'):
            with self.subTest(request=request):
                rows = self._base('stop')
                rows[-1]['data']['record']['request_sequence'] = request
                with self.assertRaisesRegex(ValueError, 'I6_N06_CLOSE_CONTROL_SEQUENCE'):
                    self._validate(rows)

        for reason in ('stop', 'lease_expired'):
            with self.subTest(reason=reason):
                rows = self._base('stop')
                rows[-1]['data']['record']['event']['payload']['reason'] = reason
                with self.assertRaisesRegex(ValueError, 'I6_N06_CLOSE_CONTROL_SEQUENCE'):
                    self._validate(rows)

        for field in ('process_complete', 'pipes_eof', 'remote_cleaned', 'receipt_written'):
            with self.subTest(field=field):
                rows = self._base('stop')
                rows[-1]['data']['record']['event']['payload'][field] = False
                with self.assertRaisesRegex(ValueError, 'I6_N06_CLOSE_CONTROL_SEQUENCE'):
                    self._validate(rows)

        rows = self._base('stop')
        rows[-1]['data']['record']['request_sequence'] = '5'
        rows[-1]['data']['record']['event']['payload']['reason'] = 'stop'
        with self.assertRaisesRegex(ValueError, 'I6_N06_CLOSE_CONTROL_SEQUENCE'):
            self._validate(rows)


class N06CloseConfirmDialogOrderTests(unittest.TestCase):
    @staticmethod
    def _rows(rows):
        return [dict(row,sequence=str(i),transport_sequence="0")
                for i,row in enumerate(rows,1)]

    def setUp(self):
        self.native={"trace":{"events":[
            {"sequence":"1"},{"sequence":"2"},{"sequence":"3"}]},"observations":[
            {"kind":"n05_dialog_baseline","data":{"phase":"open","main_target":{"window":"main"},"mapped_windows":[]},"sequence":"1","transport_sequence":"1"},
            {"kind":"n05_step_delivered","data":{"phase":"open_shortcut","target":{"window":"main"},"delivered_before":2,"delivered_after":6},"sequence":"2","transport_sequence":"2"},
            {"kind":"n05_dialog_created","data":{"name":"open","window":"child","parent":"main","target":{"window":"child"}},"sequence":"3","transport_sequence":"3"},
        ]}

    def test_trace_event_count_bounds_and_observation_positions(self):
        # The final watermark is 3. It must reference a recorded transport event.
        for count in (2,3,evidence.MAX_TRACE_EVENTS,evidence.MAX_TRACE_EVENTS+1):
            native=dict(self.native,trace={"events":[
                {"sequence":str(index+1)} for index in range(count)]})
            with self.subTest(count=count):
                result=ci._close_confirm_dialog_order(native)
                self.assertEqual(result is not None,3<=count<=evidence.MAX_TRACE_EVENTS)
        for malformed in ([None,{"sequence":"2"},{"sequence":"3"}],
                          [{"sequence":"1"},None,{"sequence":"3"}],
                          [{"sequence":"1"},{"sequence":"2"},None],
                          [{},{"sequence":"2"},{"sequence":"3"}],
                          [{"sequence":"1"},{"sequence":"1"},{"sequence":"3"}],
                          [{"sequence":"1"},{"sequence":"3"},{"sequence":"3"}]):
            with self.subTest(malformed=malformed):
                native=dict(self.native,trace={"events":malformed})
                self.assertIsNone(ci._close_confirm_dialog_order(native))
        for invalid in ("65535","65536","99999999999999999999","03","-1","3.0",3,None):
            native=copy.deepcopy(self.native)
            native["observations"][2]["transport_sequence"]=invalid
            self.assertIsNone(ci._close_confirm_dialog_order(native))
        for invalid in (None,{},{"events":None}):
            self.assertIsNone(ci._close_confirm_dialog_order(dict(self.native,trace=invalid)))

    def test_ignore_other_dialog_and_delivery_phases(self):
        rows=self.native["observations"]
        others=[dict(rows[0],data={"phase":"unsaved_close"}),
                dict(rows[1],data={"phase":"close_shortcut"}),
                dict(rows[2],data={"name":"unsaved_close"})]
        mixed=self._rows([others[0],rows[0],others[1],rows[1],rows[2],others[2]])
        self.assertEqual(ci._close_confirm_dialog_order(dict(self.native,observations=mixed)),
                         {"baseline":[1],"delivered":[3],"created":[4]})

    def test_host_event_data_extensions_are_accepted(self):
        positions=ci._close_confirm_dialog_order(self.native)
        self.assertEqual(positions,{"baseline":[0],"delivered":[1],"created":[2]})

    def test_data_extensions_are_allowed_but_extra_observation_keys_are_unconfirmed(self):
        import contextlib
        import io
        extended=copy.deepcopy(self.native)
        extended["observations"][0]["data"]["extra"]="ignored"
        self.assertEqual(ci._close_confirm_dialog_order(extended),
                         {"baseline":[0],"delivered":[1],"created":[2]})
        for event in extended["observations"]:
            event["extra"]="must not be reported"
        stderr=io.StringIO()
        with contextlib.redirect_stderr(stderr):
            ci._report_close_confirm_dialog_order(extended)
        self.assertEqual(stderr.getvalue(),
            "N06 close_confirm dialog_order=unconfirmed reason=malformed\n")

    def test_reports_first_positions_and_counts_without_input_values(self):
        import contextlib
        import io
        before=copy.deepcopy(self.native)
        stderr=io.StringIO()
        with contextlib.redirect_stderr(stderr):
            ci._report_close_confirm_dialog_order(self.native)
        self.assertEqual(stderr.getvalue(),
            "N06 close_confirm dialog_order=baseline_before_delivered_before_created "
            "positions=0,1,2\n")
        self.assertEqual(self.native,before)

    def test_missing_malformed_and_events_after_limit_are_unconfirmed(self):
        import contextlib
        import io
        samples=(
            ({"observations":None},"N06 close_confirm dialog_order=unconfirmed reason=malformed\n"),
            ({"observations":[None,{},
                {"kind":"n05_dialog_baseline","data":None}]},
             "N06 close_confirm dialog_order=unconfirmed reason=malformed\n"),
            ({"observations":[
                {"kind":"n05_dialog_baseline","data":{"phase":"open","main_target":{"window":"main"},"mapped_windows":[]},"sequence":"1","transport_sequence":"1"},
                {"kind":"n05_step_delivered","data":{"phase":"open_shortcut","target":{"window":"main"},"delivered_before":2,"delivered_after":6},"sequence":"2","transport_sequence":"2"}]},
             "N06 close_confirm dialog_order=unconfirmed baseline=0 delivered=1 created=missing\n"),
            ({"observations":self._rows([{"kind":"unrelated","data":{}} for _ in range(128)])+
                self.native["observations"]},
             "N06 close_confirm dialog_order=unconfirmed baseline=missing delivered=missing created=missing\n"),
        )
        mixed={"observations":[None]+self.native["observations"]}
        malformed_kind={"observations":[{"data":{"phase":"open"}}]+
            self.native["observations"]}
        malformed_field={"observations":[{"kind":"n05_dialog_baseline","data":{"phase":None},
            "sequence":"1","transport_sequence":"1"}]+
            self.native["observations"]}
        samples += (
            (mixed,"N06 close_confirm dialog_order=unconfirmed reason=malformed\n"),
            (malformed_kind,"N06 close_confirm dialog_order=unconfirmed reason=malformed\n"),
            (malformed_field,"N06 close_confirm dialog_order=unconfirmed reason=malformed\n"),
        )
        for native,wanted in samples:
            native["trace"]=self.native["trace"]
            stderr=io.StringIO()
            with self.subTest(native=native),contextlib.redirect_stderr(stderr):
                ci._report_close_confirm_dialog_order(native)
            self.assertEqual(stderr.getvalue(),wanted)

    def test_128_event_boundary_and_duplicate_or_missing_sequence_are_unconfirmed(self):
        observations=[{"kind":"unrelated","data":{},"sequence":str(i),"transport_sequence":str(i)}
                      for i in range(125)]
        observations=self._rows(observations+self.native["observations"])
        positions=ci._close_confirm_dialog_order(dict(self.native,observations=observations))
        self.assertEqual(positions,{"baseline":[125],"delivered":[126],"created":[127]})
        observations.append({"kind":"n05_dialog_baseline","data":{"phase":"open"},
                             "sequence":"129","transport_sequence":"129"})
        self.assertEqual(ci._close_confirm_dialog_order(dict(self.native,observations=observations)),positions)
        duplicated=copy.deepcopy(self.native)
        duplicated["observations"].insert(2,copy.deepcopy(duplicated["observations"][1]))
        duplicated["observations"]=self._rows(duplicated["observations"])
        import contextlib
        import io
        stderr=io.StringIO()
        with contextlib.redirect_stderr(stderr):
            ci._report_close_confirm_dialog_order(duplicated)
        self.assertIn("dialog_order=unconfirmed duplicate",stderr.getvalue())
        missing=copy.deepcopy(self.native)
        del missing["observations"][1]["transport_sequence"]
        self.assertIsNone(ci._close_confirm_dialog_order(missing))
        for change in ({"sequence":2},{"sequence":"1"},{"transport_sequence":"0"}):
            rows=copy.deepcopy(self.native)
            rows["observations"][1].update(change)
            self.assertIsNone(ci._close_confirm_dialog_order(rows))

    def test_diagnostic_is_gated_by_native_error_and_does_not_change_verdict(self):
        original=ci._report_close_confirm_dialog_order
        calls=[]
        ci._report_close_confirm_dialog_order=lambda native:calls.append(native)
        try:
            receipts={"n06-close_confirm-native.json":{"error":"I6_N05_DIALOG_MISSING"}}
            before=copy.deepcopy(receipts)
            ci._maybe_report_close_confirm_dialog_order(receipts)
            self.assertEqual(calls,[receipts["n06-close_confirm-native.json"]])
            self.assertEqual(receipts,before)
            calls.clear()
            ci._maybe_report_close_confirm_dialog_order({
                "n06-close_confirm-native.json":{"error":"other"}})
            ci._maybe_report_close_confirm_dialog_order({})
            self.assertEqual(calls,[])
        finally:
            ci._report_close_confirm_dialog_order=original

    def test_other_variant_error_and_reverse_order_are_reported_safely(self):
        import contextlib
        import io
        receipts={
            "n06-open_cancel-native.json":{"error":"I6_N05_DIALOG_MISSING"},
            "n06-close_confirm-native.json":{"error":"I6_N05_DIALOG_MISSING",
                                               "trace":self.native["trace"],"observations":self._rows(reversed(self.native["observations"]))},
        }
        stderr=io.StringIO()
        with contextlib.redirect_stderr(stderr):
            ci._maybe_report_close_confirm_dialog_order(receipts)
        self.assertEqual(stderr.getvalue(),
            "N06 close_confirm dialog_order=unexpected_order positions=2,1,0\n")
        self.assertNotIn("open_cancel",stderr.getvalue())
        stderr=io.StringIO()
        with contextlib.redirect_stderr(stderr):
            ci._maybe_report_close_confirm_dialog_order({
                "n06-open_cancel-native.json":{"error":"I6_N05_DIALOG_MISSING"}})
        self.assertEqual(stderr.getvalue(),"")

    def _export(self,stderr,observations,full=False,success=False):
        import contextlib
        import json
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as root:
            incoming=Path(root)/"in"
            output=Path(root)/"out"
            incoming.mkdir()
            output.mkdir()
            sample=dict.fromkeys(n06.NATIVE_KEYS)
            sample.update(trace=self.native["trace"],error="I6_N05_DIALOG_MISSING",observations=observations,
                          variant="close_confirm",schema="eidolon-i6-n06-native-v1")
            name="n06-close_confirm-native.json"
            data={name:sample}
            head="b"*40
            source={"dirty":False,"commit":head}
            if full:
                # Exercise exporter wiring. Only the failing close_confirm uses the real oracle.
                data={key:{} for key in ci.NAMES}
                data[name]=sample
                required={v:list(n06.ASSERTIONS_BY_VARIANT[v]) for v in VERSIONS}
                data["n06-validation.json"]=dict(status="pass",source=source,
                    host_v3_acceptance_passed=False,n06_four_variant_smoke_passed=True,
                    required_variants=list(VERSIONS),required_assertions=required,
                    cases=[dict(case_id="N06",variant=v,status="pass",reason="I6_OK",
                        verified_assertions=required[v],environment_disposal="not_yet") for v in VERSIONS])
                for v in VERSIONS:
                    if v=="close_confirm" and not success:
                        env=dict.fromkeys(n06.ENVIRONMENT_KEYS)
                        env["revision"]="eidolon-i6-n06-environment-v1"
                        data["n06-close_confirm-environment.json"]=env
                        continue
                    data[f"n06-{v}-native.json"]=dict(run_id=v,owner_id=v,
                        n06=dict(capture_id=v,main_target=dict(session="1")))
                    data[f"n06-acceptance-{v}.json"]=dict(run_id=v,host_v3_acceptance_passed=False)
                    data[f"n06-acceptance-{v}-validation.json"]=dict(status="incomplete",
                        host_v3_acceptance_passed=False,exit_code=2,
                        verified_case_oracles=["N06/"+v],missing=["N07/test"])
            for filename,value in data.items():
                (incoming/filename).write_text(json.dumps(value))
            image=Path(root)/"image"
            image.write_text("sha256:"+"a"*64)
            def oracle(native,env,actual_source,variant):
                if variant=="close_confirm" and not success:
                    self.assertEqual(native,sample)
                    self.assertEqual(env,data["n06-close_confirm-environment.json"])
                    self.assertEqual(actual_source,source)
                    return n06.verify(native,env,actual_source,variant)
                return dict(status="pass",verified_assertions=required[variant])
            claims=[data[f"n06-acceptance-{v}-validation.json"] for v in (VERSIONS if success else VERSIONS[:-1])] if full else []
            with (contextlib.redirect_stderr(stderr),
                  patch.object(evidence,"source_snapshot",return_value=source),
                  patch.object(evidence,"validate_acceptance",side_effect=claims),
                  patch.object(ci,"reject_mutations"),
                  patch.object(ci,"verify",side_effect=oracle) as verify):
                self.assertIs(ci.export_and_validate(incoming,output,image,head,
                    "0","0","false",Path(root),""),success)
                self.assertEqual([c.args[-1] for c in verify.call_args_list],
                                 list(VERSIONS) if full else [])
            self.assertEqual((output/name).read_bytes(),(incoming/name).read_bytes())
            self.assertTrue((output/"container.json").is_file())

    def test_simulated_successful_export_remains_silent(self):
        import io
        stderr=io.StringIO()
        self._export(stderr,[],full=True,success=True)
        self.assertEqual(stderr.getvalue(),"")

    def test_export_preserves_observed_order_and_rejection_when_created_is_missing(self):
        import io
        pair=self.native["observations"][:2]
        for events,order in ((pair,"baseline=0 delivered=1"),(pair[::-1],"baseline=1 delivered=0")):
            stderr=io.StringIO()
            self._export(stderr,self._rows(events),full=True)
            self.assertEqual(stderr.getvalue(),
                f"N06 close_confirm dialog_order=unconfirmed {order} created=missing\n")

    def test_export_path_keeps_receipts_and_container_when_diagnostic_write_fails(self):
        import io
        class FailingStderr:
            attempts=0
            def write(self,value):
                self.attempts+=1
                raise OSError("denied")
        failing=FailingStderr()
        self._export(failing,self.native["observations"])
        self.assertGreater(failing.attempts,0)
        closed=io.StringIO()
        closed.close()
        self._export(closed,self.native["observations"],full=True)


class N06ManifestTests(unittest.TestCase):
    def test_frozen_four_variants_and_34_assertions(self):
        import json
        raw=json.loads(evidence.MANIFEST_PATH.read_text())
        rows={row["variant"]:row for row in raw["cases"] if row["case_id"]=="N06"}
        self.assertEqual(tuple(rows),VERSIONS)
        self.assertEqual(len(rows),4)
        self.assertEqual(sum(len(a) for a in n06.ASSERTIONS_BY_VARIANT.values()),34)
        for name,wanted in n06.ASSERTIONS_BY_VARIANT.items():
            self.assertEqual(tuple(rows[name]["assertions"]),wanted)
            self.assertEqual(rows[name]["evidence_classes"],["R","S"])
            self.assertEqual(rows[name]["expected_product_outcome"],"complete")

    def test_main_and_dialog_phases_are_contractually_distinct(self):
        self.assertEqual(n06.DIALOG_NAMES["open_cancel"],("open",))
        self.assertEqual(n06.DIALOG_NAMES["close_confirm"],("open","unsaved_close"))
        self.assertEqual(n06.DIALOG_NAMES["unsaved_close_cancel"],
                         ("open","unsaved_close","save_as"))
        self.assertIn("close_intent_recorded",n06.ASSERTIONS_BY_VARIANT["close_confirm"])
        self.assertIn("unsaved_bytes_preserved",
                      n06.ASSERTIONS_BY_VARIANT["unsaved_close_cancel"])
        self.assertEqual(n06.expected_delivery("close_shortcut",{}),6)
        self.assertEqual(n06.expected_delivery("edit_append",{}),34)

    def test_missing_product_evidence_never_becomes_pass(self):
        for variant in VERSIONS:
            with self.subTest(variant=variant),self.assertRaises(
                    (ValueError,TypeError,KeyError)):
                n06.verify({"status":"pass","variant":variant},
                           {"file_proof":None},{},variant)


class N06IndependentFileProofTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.dir=Path(self.temp.name)
        self.fd=n05.trusted_directory(self.dir)
        self.before=n05.prepare_input(self.fd,os.getuid())

    def tearDown(self):
        os.close(self.fd)
        self.temp.cleanup()

    def test_no_output_variants_require_original_and_absence(self):
        for variant in ("open_cancel","close_confirm"):
            result=files.verify_after(self.fd,os.getuid(),self.before,variant)
            proof=files.bounded_receipt(result,"a"*32,"b"*64)
            self.assertTrue(proof["output_absent"])
            self.assertIsNone(proof["output"])
            self.assertEqual(proof["input"]["sha256"],n05.INPUT_SHA256)
            self.assertNotIn("bytes",proof["input"])
        with open(self.dir/"saved-as.txt","xb") as fp:
            fp.write(n05.INPUT_BYTES+n05.APPEND_BYTES)
        for variant in ("open_cancel","close_confirm"):
            with self.subTest(variant=variant),self.assertRaises(ValueError):
                files.verify_after(self.fd,os.getuid(),self.before,variant)

    def test_save_as_requires_exact_bytes_and_keeps_inode(self):
        for variant in ("save_as_confirm","unsaved_close_cancel"):
            with self.subTest(variant=variant),self.assertRaises(ValueError):
                files.verify_after(self.fd,os.getuid(),self.before,variant)
        with open(self.dir/"saved-as.txt","xb") as fp:
            fp.write(n05.INPUT_BYTES+n05.APPEND_BYTES)
        for variant in ("save_as_confirm","unsaved_close_cancel"):
            proof=files.bounded_receipt(files.verify_after(
                self.fd,os.getuid(),self.before,variant),"a"*32,"b"*64)
            self.assertFalse(proof["output_absent"])
            self.assertEqual(proof["output"]["size"],95)
            self.assertEqual(proof["output"]["sha256"],n05.OUTPUT_SHA256)
            self.assertNotEqual(proof["input"]["inode"],proof["output"]["inode"])

    def test_file_receipt_rejects_cross_capture_and_overwritten_source(self):
        proof=files.bounded_receipt(files.verify_after(
            self.fd,os.getuid(),self.before,"open_cancel"),"a"*32,"b"*64)
        owner={"capture_sha256":"b"*64}
        native={"run_id":"a"*32,"n06":{"capture_id":"b"*64,
            "directory":"/home/eidolon-app/n06-"+"a"*32,
            "input":"/home/eidolon-app/n06-"+"a"*32+"/input.txt",
            "output":"/home/eidolon-app/n06-"+"a"*32+"/saved-as.txt"}}
        env={"schema":1,"run_id":"a"*32,
             "app":{"uid":os.getuid()},
             "driver":{"uid":os.getuid()+1},"file_proof":proof}
        self.assertTrue(n06.verify_files(env,native,owner,"open_cancel"))
        for name,mutation in (
            ("foreign_capture",lambda p:p.update(capture_id="f"*64)),
            ("input_digest",lambda p:p["input"].update(sha256="f"*64)),
            ("changed_inode",lambda p:p["input"].update(inode=999)),
            ("wrong_absence",lambda p:p.update(output_absent=False)),
        ):
            changed=copy.deepcopy(env)
            mutation(changed["file_proof"])
            with self.subTest(name=name),self.assertRaises(ValueError):
                n06.verify_files(changed,native,owner,"open_cancel")


if __name__=="__main__":
    unittest.main()
