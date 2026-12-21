use std::ffi::c_void;
use windows::core::{GUID, HRESULT, PCWSTR, PWSTR};
use windows::Win32::Devices::FunctionDiscovery::PKEY_Device_FriendlyName;
use windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume;
use windows::Win32::Media::Audio::{
    eCommunications, eConsole, eMultimedia, eRender, ERole, IMMDeviceCollection,
    IMMDeviceEnumerator, MMDeviceEnumerator, DEVICE_STATE_ACTIVE,
};
use windows::Win32::System::Com::StructuredStorage::PropVariantClear;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL,
    COINIT_APARTMENTTHREADED, STGM_READ,
};

// {870AF99C-171D-4F9E-AF0D-E63DF40C2BC9}
const CLSID_POLICY_CONFIG_CLIENT: GUID = GUID::from_u128(0x870af99c_171d_4f9e_af0d_e63df40c2bc9);
// {F8679F50-850A-41CF-9C72-430F290290C8}
const IID_IPOLICY_CONFIG: GUID = GUID::from_u128(0xf8679f50_850a_41cf_9c72_430f290290c8);
// {568B9108-44BF-40B4-9006-86AFE5B5A620}
const IID_IPOLICY_CONFIG_VISTA: GUID = GUID::from_u128(0x568b9108_44bf_40b4_9006_86afe5b5a620);

const RPC_E_CHANGED_MODE_HR: HRESULT = HRESULT(0x80010106u32 as i32);

#[repr(C)]
struct PolicyConfigVtbl {
    query_interface: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT,
    add_ref: unsafe extern "system" fn(*mut c_void) -> u32,
    release: unsafe extern "system" fn(*mut c_void) -> u32,
    _get_mix_format: usize,
    _get_device_format: usize,
    _reset_device_format: usize,
    _set_device_format: usize,
    _get_processing_period: usize,
    _set_processing_period: usize,
    _get_share_mode: usize,
    _set_share_mode: usize,
    _get_property_value: usize,
    _set_property_value: usize,
    // Slot 13: HRESULT SetDefaultEndpoint(PCWSTR wszDeviceId, ERole eRole)
    set_default_endpoint: unsafe extern "system" fn(*mut c_void, PCWSTR, ERole) -> HRESULT,
    _set_endpoint_visibility: usize,
}

#[repr(C)]
struct PolicyConfigRaw {
    vtbl: *const PolicyConfigVtbl,
}

struct ComScope {
    should_uninit: bool,
}

impl ComScope {
    fn enter() -> Result<Self, String> {
        let hr = unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED) };
        if hr.is_ok() {
            Ok(Self { should_uninit: true })
        } else if hr == RPC_E_CHANGED_MODE_HR {
            Ok(Self { should_uninit: false })
        } else {
            Err(format!("COM initialization failed: {hr:?}"))
        }
    }
}

impl Drop for ComScope {
    fn drop(&mut self) {
        if self.should_uninit {
            unsafe { CoUninitialize() };
        }
    }
}

pub struct VirtualCableRouteGuard {
    restore_id: Option<String>,
    pub previous_name: String,
    pub virtual_name: String,
}

impl Drop for VirtualCableRouteGuard {
    fn drop(&mut self) {
        if let Some(id) = self.restore_id.as_deref() {
            let _ = set_default_endpoint_all_roles(id);
        }
    }
}

fn is_vb_primary_output(name: &str) -> bool {
    let lower = name.to_lowercase();
    (lower.contains("vb-audio") || lower.contains("virtual cable") || lower.contains("cable input"))
        && !lower.contains("16 ch")
}

fn is_physical_speaker_candidate(name: &str) -> bool {
    let lower = name.to_lowercase();
    !lower.contains("vb-audio")
        && !lower.contains("virtual cable")
        && !lower.contains("cable in")
        && !lower.contains("droidcam")
}

unsafe fn pwstr_to_string_and_free(ptr: PWSTR) -> String {
    if ptr.is_null() {
        return String::new();
    }
    let s = ptr.to_string().unwrap_or_default();
    CoTaskMemFree(Some(ptr.as_ptr() as *const c_void));
    s
}

struct EndpointEntry {
    id: String,
    name: String,
}

fn list_active_render_endpoints() -> Result<(Option<EndpointEntry>, Vec<EndpointEntry>), String> {
    let _com = ComScope::enter()?;
    unsafe {
        let enumerator: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)
            .map_err(|e| format!("MMDeviceEnumerator failed: {e}"))?;

        let default_entry = enumerator
            .GetDefaultAudioEndpoint(eRender, eMultimedia)
            .ok()
            .and_then(|dev| {
                let id_pw = dev.GetId().ok()?;
                let id = pwstr_to_string_and_free(id_pw);
                let name = read_device_friendly_name(&dev).unwrap_or_else(|| "Windows Default".to_string());
                Some(EndpointEntry { id, name })
            });

        let collection: IMMDeviceCollection = enumerator
            .EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE)
            .map_err(|e| format!("EnumAudioEndpoints failed: {e}"))?;
        let count = collection.GetCount().map_err(|e| format!("GetCount failed: {e}"))?;

        let mut list = Vec::with_capacity(count as usize);
        for idx in 0..count {
            if let Ok(dev) = collection.Item(idx) {
                if let Ok(id_pw) = dev.GetId() {
                    let id = pwstr_to_string_and_free(id_pw);
                    let name = read_device_friendly_name(&dev).unwrap_or_default();
                    if !name.is_empty() {
                        list.push(EndpointEntry { id, name });
                    }
                }
            }
        }
        Ok((default_entry, list))
    }
}

unsafe fn read_device_friendly_name(dev: &windows::Win32::Media::Audio::IMMDevice) -> Option<String> {
    let store = dev.OpenPropertyStore(STGM_READ).ok()?;
    let mut prop = store.GetValue(&PKEY_Device_FriendlyName).ok()?;
    let pwsz = prop.Anonymous.Anonymous.Anonymous.pwszVal;
    let out = if !pwsz.is_null() {
        pwsz.to_string().ok()
    } else {
        None
    };
    let _ = PropVariantClear(&mut prop);
    out
}

fn set_default_endpoint_all_roles(device_id: &str) -> Result<(), String> {
    let _com = ComScope::enter()?;
    let wide: Vec<u16> = device_id.encode_utf16().chain(std::iter::once(0)).collect();

    unsafe {
        let mut raw_ptr: *mut c_void = std::ptr::null_mut();
        let unk: windows::core::IUnknown = CoCreateInstance(
            &CLSID_POLICY_CONFIG_CLIENT,
            None,
            CLSCTX_ALL,
        )
        .map_err(|e| format!("PolicyConfig client creation failed: {e}"))?;

        let hr = (windows::core::Interface::vtable(&unk).QueryInterface)(
            windows::core::Interface::as_raw(&unk),
            &IID_IPOLICY_CONFIG,
            &mut raw_ptr,
        );
        if hr.is_err() || raw_ptr.is_null() {
            raw_ptr = std::ptr::null_mut();
            let hr_vista = (windows::core::Interface::vtable(&unk).QueryInterface)(
                windows::core::Interface::as_raw(&unk),
                &IID_IPOLICY_CONFIG_VISTA,
                &mut raw_ptr,
            );
            if hr_vista.is_err() || raw_ptr.is_null() {
                return Err(format!("PolicyConfig QI failed: {hr_vista:?}"));
            }
        }

        let cfg = raw_ptr as *mut PolicyConfigRaw;
        let set_fn = (*(*cfg).vtbl).set_default_endpoint;
        let release_fn = (*(*cfg).vtbl).release;

        let mut last_err = HRESULT(0);
        for role in [eConsole, eMultimedia, eCommunications] {
            let hr = set_fn(raw_ptr, PCWSTR(wide.as_ptr()), role);
            if hr.is_err() {
                last_err = hr;
            }
        }
        release_fn(raw_ptr);

        if last_err.is_err() {
            return Err(format!("SetDefaultEndpoint failed: {last_err:?}"));
        }
        Ok(())
    }
}

pub fn has_virtual_cable_output() -> Option<String> {
    let (_, list) = list_active_render_endpoints().ok()?;
    list.into_iter()
        .find(|e| is_vb_primary_output(&e.name))
        .map(|e| e.name)
}

pub fn get_default_render_volume_pct() -> Result<u32, String> {
    let _com = ComScope::enter()?;
    unsafe {
        let enumerator: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)
            .map_err(|e| format!("MMDeviceEnumerator failed: {e}"))?;
        let device = enumerator
            .GetDefaultAudioEndpoint(eRender, eConsole)
            .map_err(|e| format!("GetDefaultAudioEndpoint failed: {e}"))?;
        let endpoint_vol: IAudioEndpointVolume = device
            .Activate(CLSCTX_ALL, None)
            .map_err(|e| format!("IAudioEndpointVolume activate failed: {e}"))?;
        let scalar = endpoint_vol
            .GetMasterVolumeLevelScalar()
            .map_err(|e| format!("GetMasterVolumeLevelScalar failed: {e}"))?;
        Ok((scalar.clamp(0.0, 1.0) * 100.0).round() as u32)
    }
}

pub fn set_default_render_volume_pct(pct: u32) -> Result<(), String> {
    let _com = ComScope::enter()?;
    let target = (pct.min(100) as f32) / 100.0;
    unsafe {
        let enumerator: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)
            .map_err(|e| format!("MMDeviceEnumerator failed: {e}"))?;
        let device = enumerator
            .GetDefaultAudioEndpoint(eRender, eConsole)
            .map_err(|e| format!("GetDefaultAudioEndpoint failed: {e}"))?;
        let endpoint_vol: IAudioEndpointVolume = device
            .Activate(CLSCTX_ALL, None)
            .map_err(|e| format!("IAudioEndpointVolume activate failed: {e}"))?;
        endpoint_vol
            .SetMasterVolumeLevelScalar(target, std::ptr::null())
            .map_err(|e| format!("SetMasterVolumeLevelScalar failed: {e}"))?;
        Ok(())
    }
}

pub fn activate_virtual_cable_route() -> Result<VirtualCableRouteGuard, String> {
    let (default_entry, list) = list_active_render_endpoints()?;
    let vb = list
        .iter()
        .find(|e| is_vb_primary_output(&e.name))
        .ok_or_else(|| "VB-Audio Virtual Cable playback endpoint not found".to_string())?;

    let (restore_id, previous_name) = match &default_entry {
        Some(cur) if cur.id != vb.id && is_physical_speaker_candidate(&cur.name) => {
            (Some(cur.id.clone()), cur.name.clone())
        }
        _ => {
            if let Some(hw) = list.iter().find(|e| is_physical_speaker_candidate(&e.name)) {
                (Some(hw.id.clone()), hw.name.clone())
            } else {
                (None, "Windows Default".to_string())
            }
        }
    };

    if default_entry.as_ref().map(|d| d.id.as_str()) != Some(vb.id.as_str()) {
        set_default_endpoint_all_roles(&vb.id)?;
    }

    Ok(VirtualCableRouteGuard {
        restore_id,
        previous_name,
        virtual_name: vb.name.clone(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn switches_to_virtual_cable_and_restores_default_cleanly() {
        let (before_def, list) = list_active_render_endpoints().expect("enumerate active render endpoints");
        let before_name = before_def.as_ref().map(|d| d.name.clone()).unwrap_or_default();
        println!("Before default endpoint: {before_name} (count={})", list.len());

        let guard = activate_virtual_cable_route().expect("activate VB-Audio virtual cable route");
        println!("Activated: {} (prev={})", guard.virtual_name, guard.previous_name);

        let (mid_def, _) = list_active_render_endpoints().expect("check default during guard");
        let mid_name = mid_def.as_ref().map(|d| d.name.clone()).unwrap_or_default();
        assert!(
            is_vb_primary_output(&mid_name),
            "Expected VB-Audio Virtual Cable active during guard, got {mid_name}"
        );

        drop(guard);

        let (after_def, _) = list_active_render_endpoints().expect("check default after drop");
        let after_name = after_def.as_ref().map(|d| d.name.clone()).unwrap_or_default();
        println!("Restored default endpoint: {after_name}");
        assert_eq!(after_name, before_name);
    }
}
