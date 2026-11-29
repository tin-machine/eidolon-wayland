use super::*;
use std::cell::RefCell;

thread_local! {
    static TRACKING: RefCell<Option<Tracking>> = const { RefCell::new(None) };
}

struct Tracking {
    session: xr::Session,
    instance: xr::Instance,
    space: xr::Space,
    left: xr::HandTrackerEXT,
    right: xr::HandTrackerEXT,
    destroy_space: pfn::DestroySpace,
    destroy_tracker: pfn::DestroyHandTrackerEXT,
    locate: pfn::LocateHandJointsEXT,
    time: pfn::ConvertTimespecTimeToTimeKHR,
}

impl Tracking {
    fn new(api: Session, unobstructed: bool) -> Result<Self, String> {
        let create_space = load!(&api, CreateReferenceSpace);
        let create_tracker = load!(&api, CreateHandTrackerEXT);
        let mut tracking = Self {
            session: api.session,
            instance: api.instance,
            space: xr::Space::NULL,
            left: xr::HandTrackerEXT::NULL,
            right: xr::HandTrackerEXT::NULL,
            destroy_space: load!(&api, DestroySpace),
            destroy_tracker: load!(&api, DestroyHandTrackerEXT),
            locate: load!(&api, LocateHandJointsEXT),
            time: load!(&api, ConvertTimespecTimeToTimeKHR),
        };
        let space_info = xr::ReferenceSpaceCreateInfo {
            ty: xr::ReferenceSpaceCreateInfo::TYPE,
            next: ptr::null(),
            reference_space_type: xr::ReferenceSpaceType::LOCAL_FLOOR,
            pose_in_reference_space: xr::Posef::IDENTITY,
        };
        check("hand base space", unsafe {
            create_space(api.session, &space_info, &mut tracking.space)
        })?;
        let mut source = xr::HandTrackingDataSourceEXT::UNOBSTRUCTED;
        let source_info = xr::HandTrackingDataSourceInfoEXT {
            ty: xr::HandTrackingDataSourceInfoEXT::TYPE,
            next: ptr::null(),
            requested_data_source_count: 1,
            requested_data_sources: &mut source,
        };
        let next = if unobstructed {
            ptr::from_ref(&source_info).cast()
        } else {
            ptr::null()
        };
        for (hand, tracker) in [
            (xr::HandEXT::LEFT, &mut tracking.left),
            (xr::HandEXT::RIGHT, &mut tracking.right),
        ] {
            let info = xr::HandTrackerCreateInfoEXT {
                ty: xr::HandTrackerCreateInfoEXT::TYPE,
                next,
                hand,
                hand_joint_set: xr::HandJointSetEXT::DEFAULT,
            };
            check("create hand tracker", unsafe {
                create_tracker(api.session, &info, tracker)
            })?;
        }
        Ok(tracking)
    }

    fn sample(&self, tracker: xr::HandTrackerEXT, time: xr::Time, out: &mut [f32]) {
        let info = xr::HandJointsLocateInfoEXT {
            ty: xr::HandJointsLocateInfoEXT::TYPE,
            next: ptr::null(),
            base_space: self.space,
            time,
        };
        let mut joints = [xr::HandJointLocationEXT::default(); xr::HAND_JOINT_COUNT_EXT];
        let mut aim = xr::HandTrackingAimStateFB {
            ty: xr::HandTrackingAimStateFB::TYPE,
            next: ptr::null_mut(),
            status: xr::HandTrackingAimFlagsFB::EMPTY,
            aim_pose: xr::Posef::IDENTITY,
            pinch_strength_index: 0.0,
            pinch_strength_middle: 0.0,
            pinch_strength_ring: 0.0,
            pinch_strength_little: 0.0,
        };
        let mut locations = xr::HandJointLocationsEXT {
            ty: xr::HandJointLocationsEXT::TYPE,
            next: ptr::from_mut(&mut aim).cast(),
            is_active: false.into(),
            joint_count: joints.len() as u32,
            joint_locations: joints.as_mut_ptr(),
        };
        if unsafe { (self.locate)(tracker, &info, &mut locations) } != xr::Result::SUCCESS
            || !bool::from(locations.is_active)
        {
            return;
        }
        let palm = joints[xr::HandJointEXT::PALM.into_raw() as usize];
        let valid = xr::SpaceLocationFlags::POSITION_VALID
            | xr::SpaceLocationFlags::POSITION_TRACKED
            | xr::SpaceLocationFlags::ORIENTATION_VALID
            | xr::SpaceLocationFlags::ORIENTATION_TRACKED;
        if palm.location_flags.contains(valid) {
            out[0] = 1.0;
            out[1..8].copy_from_slice(&sdk_pose(palm.pose));
            out[35] = palm.radius;
        }
        // Report joints independently. A missing palm must not hide the tapping index tip.
        let positions = [
            xr::HandJointEXT::WRIST,
            xr::HandJointEXT::MIDDLE_PROXIMAL,
            xr::HandJointEXT::INDEX_TIP,
            xr::HandJointEXT::INDEX_INTERMEDIATE,
            xr::HandJointEXT::MIDDLE_INTERMEDIATE,
            xr::HandJointEXT::RING_INTERMEDIATE,
        ];
        let position_flags =
            xr::SpaceLocationFlags::POSITION_VALID | xr::SpaceLocationFlags::POSITION_TRACKED;
        let mut tracked = 0u8;
        for (index, id) in positions.into_iter().enumerate() {
            let joint = joints[id.into_raw() as usize];
            let p = joint.pose.position;
            if joint.location_flags.contains(position_flags)
                && [p.x, p.y, p.z].iter().all(|value| value.is_finite())
            {
                let start = 17 + index * 3;
                out[start..start + 3].copy_from_slice(&[p.x, p.y, -p.z]);
                // Keep the index tip and finger surface radii together after the palm radius.
                if index >= 2 {
                    out[34 + index] = joint.radius;
                }
                tracked |= 1 << index;
            }
        }
        out[16] = f32::from(tracked);
        // Slot 8 carries aim and system ownership independently of joint validity.
        // Keep passive joints available when the runtime reserves this hand's input.
        let flags = aim.status;
        let mut state: u8 = 0;
        if flags.contains(xr::HandTrackingAimFlagsFB::VALID) {
            state |= 1;
            out[9..16].copy_from_slice(&sdk_pose(aim.aim_pose));
        }
        if flags.contains(xr::HandTrackingAimFlagsFB::INDEX_PINCHING) {
            state |= 2;
        }
        if flags.contains(xr::HandTrackingAimFlagsFB::MIDDLE_PINCHING) {
            state |= 4;
        }
        if flags.contains(xr::HandTrackingAimFlagsFB::SYSTEM_GESTURE) {
            state |= 8;
        }
        if flags.contains(xr::HandTrackingAimFlagsFB::MENU_PRESSED) {
            state |= 16;
        }
        out[8] = f32::from(state);
    }
}

fn sdk_pose(pose: xr::Posef) -> [f32; 7] {
    let p = pose.position;
    let q = pose.orientation;
    [p.x, p.y, -p.z, -q.x, -q.y, q.z, q.w]
}

impl Drop for Tracking {
    fn drop(&mut self) {
        unsafe {
            if self.left != xr::HandTrackerEXT::NULL {
                (self.destroy_tracker)(self.left);
            }
            if self.right != xr::HandTrackerEXT::NULL {
                (self.destroy_tracker)(self.right);
            }
            if self.space != xr::Space::NULL {
                (self.destroy_space)(self.space);
            }
        }
    }
}

pub(crate) fn sample(
    instance: u64,
    session: u64,
    proc_addr: usize,
    unobstructed: bool,
    out: &mut [f32; 80],
) -> bool {
    if instance == 0 || session == 0 || proc_addr == 0 {
        return false;
    }
    let session = xr::Session::from_raw(session);
    let instance = xr::Instance::from_raw(instance);
    TRACKING.with(|cell| {
        let mut tracker = cell.borrow_mut();
        if tracker
            .as_ref()
            .is_some_and(|old| old.instance != instance || old.session != session)
        {
            // OpenXR already reclaimed child handles when the old SDK session ended.
            std::mem::forget(tracker.take());
        }
        if tracker.is_none() {
            let get = unsafe { std::mem::transmute(proc_addr) };
            let Ok(value) = Tracking::new(
                Session {
                    instance,
                    session,
                    get,
                },
                unobstructed,
            ) else {
                return false;
            };
            *tracker = Some(value);
        }
        let current = tracker.as_ref().unwrap();
        let mut now = libc::timespec {
            tv_sec: 0,
            tv_nsec: 0,
        };
        let mut time = xr::Time::from_nanos(0);
        if unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut now) } != 0
            || unsafe { (current.time)(instance, &now, &mut time) } != xr::Result::SUCCESS
        {
            return true;
        }
        current.sample(current.left, time, &mut out[..40]);
        current.sample(current.right, time, &mut out[40..]);
        true
    })
}

pub(crate) fn close(instance: u64, session: u64) {
    TRACKING.with(|cell| {
        let mut tracking = cell.borrow_mut();
        if tracking.as_ref().is_some_and(|old| {
            old.instance.into_raw() == instance && old.session.into_raw() == session
        }) {
            tracking.take();
        }
    });
}
