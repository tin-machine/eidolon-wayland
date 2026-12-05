"""targetなし/非表示のcallbackや、古い画面/SDK未適用/回収漏れを成功にしない。"""
import copy
import hashlib
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parents[1]))
from quest_checks import foot_result, foot_sdk_result, two_windows_result


class FootTests(unittest.TestCase):
    def test_two_windows_require_independent_progress_hidden_selection_reset_and_reclaim(self):
        fixture=self.fixture();proof=fixture['check']
        proof.update(case='two-windows',first='1',second='2',third='3',synthetic_input=True,
            physical_input_verified=False,text_verified=False,sdk_layers_verified=False,stale_resize_rejected=True,running_observed_ms=73000)
        base=copy.deepcopy(proof['cycles'][0]['runtime']);rows=[]
        for i,stage in enumerate(['two','one_surface_missing','resized','third_hidden','switched','closed_one','long_running']):
            state=copy.deepcopy(base);state.update(activity_visible=True,xr_state='FOCUSED')
            logical=['1','2','3'] if i in (3,4) else ['1','2']
            visible=['2'] if i==1 else (['3','2'] if i==4 else ['1','2'])
            state['app'].update(visible_windows=['3','2'] if i==4 else ['1','2'],windows=[dict(window=w,life='Mapped',frame=str(10+i),logical_size=dict(width=1280,height=720),resize=dict(phase='applied')) for w in logical])
            state['app']['input'].update(focus_window='3' if i==4 else '2',delivered=6 if i>=4 else 2,pressed=0,pointer=dict(pressed=0))
            state['render']['targets']=[];state['panels']=[];pixels={}
            for w in visible:
                generation='2' if w=='2' else ('6' if w=='3' else ('1' if i==0 else ('4' if i<5 else '8')))
                key=dict(session='1',window=w,scene='1',generation=generation)
                state['render']['targets'].append(dict(role='windows',key=key,frames=3,content_frame=str(10+i),width=1280,height=720))
                state['panels'].append(dict(target=key,action='create',applied=True,error=None,slot=1 if w=='2' else 0,surface_size=dict(width=1280,height=720)))
                count=3+i*6
                pixels[w]=dict(non_uniform_images=1,distinct_images=count,sample_step=4,hashes=[f'{n:064x}' for n in range(count)])
            rows.append(dict(stage=stage,runtime=state,pixels=pixels))
        proof['cycles']=rows;proof['after_stop']['app']['windows']=[]
        package=dict(dependencies=dict(waypipe=dict(sha256='0'*64)))
        def judge(value):return two_windows_result(value,'a'*32,dict(profile='debug'),4242,4343,package)
        with patch('quest_checks.instrumentation_result',return_value=True):
            self.assertTrue(judge(fixture))
            for path,value in [(['physical_input_verified'],True),(['running_observed_ms'],1000),
                    (['cycles',3,'runtime','app','visible_windows'],['1','2','3']),
                    (['cycles',4,'runtime','app','input','pressed'],1),
                    (['cycles',1,'pixels','2','distinct_images'],3),
                    (['after_stop','transport','workers'],1)]:
                bad=copy.deepcopy(fixture);target=bad['check']
                for key in path[:-1]:target=target[key]
                target[path[-1]]=value
                with self.subTest(path=path),self.assertRaises(ValueError):judge(bad)

    def test_native_resize_surface_loss_old_generation_and_input_are_required(self):
        fixture=self.fixture();result=fixture['check'];result.update(case='resize-native',synthetic_input=True,physical_input_verified=False,text_verified=False,stale_resize_rejected=True)
        baseline=dict(delivered=0,pressed=0,pointer=dict(pressed=0,buttons=0,axis_frames=0))
        result['input_before']=copy.deepcopy(baseline)
        rows=[]
        for i,stage in enumerate(['first','lost','recreated','input']):
            state=copy.deepcopy(result['cycles'][0 if i<2 else 1]['runtime'])
            size=dict(width=800,height=500) if i==0 else dict(width=1280,height=720)
            window=state['app']['windows'][0]
            window.update(logical_size=size,resize=dict(phase='applied',requested_logical_size=size,committed_size=size))
            if i==1:state['render']['targets']=[]
            if i==3:state['app']['input'].update(focus_window=result['window'],delivered=6,pressed=0,pointer=dict(pressed=0,buttons=2,axis_frames=2))
            rows.append(dict(stage=stage,runtime=state))
        result['resize_cycles']=rows
        package=dict(dependencies=dict(waypipe=dict(sha256='0'*64),keymaps=dict(us=dict(sha256='1'*64))))
        def judge(value):return foot_result(value,'a'*32,dict(profile='debug'),4242,4343,package,case='resize-native')
        with patch('quest_checks.instrumentation_result',return_value=True):
            self.assertTrue(judge(fixture))
            for index,section,field,value in [(0,'resize','phase','awaiting_commit'),(2,'resize','committed_size',dict(width=800,height=500)),(3,'input','pressed',1),(3,'input','delivered',5)]:
                bad=copy.deepcopy(fixture);app=bad['check']['resize_cycles'][index]['runtime']['app']
                (app['input'] if section=='input' else app['windows'][0][section])[field]=value
                with self.subTest(index=index,field=field),self.assertRaises(ValueError):judge(bad)
            fixture['check']['stale_resize_rejected']=False
            with self.assertRaises(ValueError):judge(fixture)

    def fixture(self):
        nonce = 'a'*32
        token = hashlib.sha256(nonce.encode()).hexdigest()[:16]
        def state(callbacks, paused=False):
            local = dict(uid=4242, child_uid=4242, executable_sha256='0'*64, workers=1, owned_groups=1, error=None)
            forward = dict(uid=4343, nonce=token, mode='foot_fixture', state='running', error=None,
                           registered=True, tools=dict(foot=dict(version='1.28.0')))
            return dict(state='Ready', app=dict(session='1', nonce=token, mode='foot_fixture', callback_clock='target-driven',
                        ready=True, error=None, pool_rejections=0, local=local, callbacks=callbacks, non_uniform=True,
                        windows=[dict(window='1', life='Mapped', frame=str(callbacks))],
                        input=dict(keyboard=True, layout='us', include_paths=0, keymap_sha256='1'*64)),
                        transport=dict(state='Ready', session='1', credential_requests=1, app_forward=forward),
                        render=dict(mode='windows', error=None, latest_images=1, targets=[], contexts=1, paused=paused,
                                    composition=dict(updates=5, textures=1)))
        rows = []
        for cycle, generation, callbacks, count in [(1, '1', 6, 4), (2, '3', 15, 8)]:
            current = state(callbacks)
            key = dict(session='1', window='1', scene='1', generation=generation)
            current['render']['targets'] = [dict(role='windows', key=key, content_frame=str(callbacks),
                width=1024 if cycle == 1 else 800, height=768 if cycle == 1 else 600)]
            current['panels'] = [dict(target=key, command_seq=generation, action='create', applied=True, error=None)]
            rows.append(dict(generation=cycle, target_generation=generation, runtime=current,
                pixels=dict(distinct_images=count, non_uniform_images=count, sample_step=4, hashes=[f'{i:064x}' for i in range(count)])))
        after = dict(state='Stopped', app=dict(state='stopped', directory_cleaned=True, error=None,
            clients=0, objects=0, surfaces=0, pool_bytes=0, pixel_bytes=0, pool_count=0,
            local=dict(workers=0, owned_groups=0, waited=True), input=dict(keyboard=False)),
            transport=dict(workers=0, tokio_threads=0, owned_connections=0, pending_cleanup=[],
                app_forward=dict(state='stopped', error=None, remote_cleaned=True, forward_cancelled=True, pending_cleanup=[],
                    remote=dict(finished=dict(reason='Stop', cleaned=True, group_alive=False, pipes_closed=True)))),
            render=dict(targets=[], workers=0, contexts=0, latest_images=0, queued=0, composition=dict(textures=0, texture_bytes=0)))
        result = dict(case='foot', nonce=nonce, result='pass', session='1', window='1', token=token, credential_requests=1,
            consumer='ImageReader', synthetic_visibility=True, consumer_worker_stopped=True, before_target=state(0), cycles=rows,
            pause=state(7, True), pause_held=state(7, True), resumed=state(10), after_stop=after, accept_ms=0, stop_ms=150)
        scrolling = copy.deepcopy(rows[1]['runtime'])
        scrolling['app']['callbacks'] = 30
        result['scroll'] = dict(observed_ms=4000, callbacks_before=20, runtime=scrolling,
            pixels=dict(lower_distinct_images=5, lower_non_uniform_images=5, lower_hashes=[f'{i:064x}' for i in range(5)]))
        return dict(schema=1, build_info=dict(profile='debug'), check=result)

    def test_fake_present_virtual_clock_stale_surface_unapplied_sdk_and_leaks_are_rejected(self):
        package = dict(dependencies=dict(waypipe=dict(sha256='0'*64), keymaps=dict(us=dict(sha256='1'*64))))
        def judge(snapshot):
            return foot_result(snapshot, 'a'*32, dict(profile='debug'), 4242, 4343, package)
        fixture = self.fixture()
        with patch('quest_checks.instrumentation_result', return_value=True):
            self.assertTrue(judge(fixture))
            for path, value in [
                (['before_target','app','callbacks'],1),
                (['cycles',0,'runtime','app','callback_clock'],'virtual'),
                (['cycles',0,'runtime','app','local','child_uid'],4343),
                (['cycles',0,'runtime','app','input','include_paths'],1),
                (['cycles',0,'runtime','render','targets',0,'content_frame'],'5'),
                (['cycles',1,'target_generation'],'1'),
                (['cycles',0,'runtime','panels',0,'applied'],False),
                (['cycles',0,'pixels','non_uniform_images'],0),
                (['cycles',0,'pixels','distinct_images'],0),
                (['pause_held','app','callbacks'],8),
                (['scroll','observed_ms'],200),(['scroll','pixels','lower_distinct_images'],0),
                (['after_stop','render','contexts'],1),
                (['after_stop','transport','app_forward','remote','finished','group_alive'],True),
            ]:
                bad = copy.deepcopy(fixture); current = bad['check']
                for key in path[:-1]: current = current[key]
                current[path[-1]] = value
                with self.subTest(path=path), self.assertRaises(ValueError): judge(bad)

    def test_sdk_scope_requires_actual_visibility_panel_ack_recreation_and_ui_restore(self):
        fixture = self.fixture()
        result = fixture['check']
        result.update(consumer='SDK', synthetic_visibility=False, product_host_path=True, hmd_verified=False,
                      old_handle='1', new_handle='2', stop=dict(old_runtime_destroyed=True, stop_ms=150))
        for index, row in enumerate(result['cycles']):
            state = row['runtime']
            state.update(scene='1', activity_visible=True, xr_state='FOCUSED')
            state['app'].update(mode='foot', copies=10)
            state['transport']['app_forward']['mode'] = 'foot'
            target = state['render']['targets'][0]
            state['app']['windows'][0]['logical_size'] = dict(width=2046, height=1498)
            state['panels'][0]['surface_size'] = dict(width=2046, height=1498)
            target.update(frames=3, width=2046, height=1498)
            row['adapter'] = dict(bindings=1, listeners=1, created=2+index, destroyed=1+index)
        result['restored'] = dict(state='Ready', activity_visible=True, xr_state='FOCUSED',
            transport=dict(state='Idle', pending_cleanup=[]),
            render=dict(mode='diagnostic', targets=[dict(role='diagnostic', readback=True, frames=3)]))
        package = dict(dependencies=dict(waypipe=dict(sha256='0'*64), keymaps=dict(us=dict(sha256='1'*64))))
        def judge(value):
            return foot_sdk_result(value, 'a'*32, dict(profile='debug'), 4242, 4343, package)
        self.assertTrue(judge(fixture))
        for path, value in [
            (['synthetic_visibility'],True),(['hmd_verified'],True),
            (['cycles',0,'runtime','activity_visible'],False),
            (['cycles',0,'runtime','xr_state'],'IDLE'),
            (['cycles',0,'runtime','panels',0,'applied'],False),
            (['cycles',1,'adapter','destroyed'],1),
            (['cycles',0,'runtime','render','targets',0,'width'],1024),
            (['new_handle'],'1'),(['restored','transport','pending_cleanup'],['fixture']),
        ]:
            bad = copy.deepcopy(fixture); current = bad['check']
            for key in path[:-1]: current = current[key]
            current[path[-1]] = value
            with self.subTest(path=path), self.assertRaises(ValueError): judge(bad)
