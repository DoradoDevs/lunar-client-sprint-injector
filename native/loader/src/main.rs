//! SprintInjector native loader.
//!
//! Invoked by the Java injector with:
//!     native-loader.exe <target-pid> <bootstrap-dll-path>
//!
//! Performs the standard Win32 DLL-injection sequence:
//!   1. OpenProcess on the target PID with the rights we need
//!   2. VirtualAllocEx to reserve room for the DLL path string in the target
//!   3. WriteProcessMemory to copy the (UTF-16, null-terminated) path in
//!   4. GetProcAddress(LoadLibraryW) in our own kernel32 — same address in
//!      the target on Windows (ASLR randomizes per boot, not per process,
//!      and kernel32 is one of the modules that gets the same VA across all
//!      processes in a session)
//!   5. CreateRemoteThread with LoadLibraryW as the start routine and the
//!      remote buffer as the argument — Windows runs it on a new thread
//!      inside the target, which loads our DLL and fires its DllMain
//!   6. WaitForSingleObject so we exit only after DllMain returned
//!   7. Cleanup remote allocation + handles
//!
//! Public reference for this pattern: Microsoft's classic write-up at
//! learn.microsoft.com/en-us/windows/win32/dlls/using-dlls and any of
//! the standard Windows internals texts. Not novel.

use std::env;
use std::ffi::{c_void, OsStr};
use std::os::windows::ffi::OsStrExt;
use std::process::ExitCode;
use std::ptr;

use windows_sys::Win32::Foundation::{CloseHandle, GetLastError, HANDLE, WAIT_OBJECT_0};
use windows_sys::Win32::System::Diagnostics::Debug::WriteProcessMemory;
use windows_sys::Win32::System::LibraryLoader::{GetModuleHandleW, GetProcAddress};
use windows_sys::Win32::System::Memory::{
    VirtualAllocEx, VirtualFreeEx, MEM_COMMIT, MEM_RELEASE, MEM_RESERVE, PAGE_READWRITE,
};
use windows_sys::Win32::System::Threading::{
    OpenProcess, WaitForSingleObject, INFINITE, PROCESS_CREATE_THREAD,
    PROCESS_QUERY_INFORMATION, PROCESS_VM_OPERATION, PROCESS_VM_READ, PROCESS_VM_WRITE,
};

// CreateRemoteThread isn't exported by windows-sys 0.52 under Win32::System::Threading
// despite being in kernel32.dll. Bind it manually using the Win32 SDK signature.
// https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createremotethread
type LpThreadStartRoutine = Option<unsafe extern "system" fn(*mut c_void) -> u32>;

#[link(name = "kernel32")]
extern "system" {
    fn CreateRemoteThread(
        hProcess: HANDLE,
        lpThreadAttributes: *const c_void,
        dwStackSize: usize,
        lpStartAddress: LpThreadStartRoutine,
        lpParameter: *mut c_void,
        dwCreationFlags: u32,
        lpThreadId: *mut u32,
    ) -> HANDLE;
}

fn main() -> ExitCode {
    let args: Vec<String> = env::args().collect();
    if args.len() != 3 {
        eprintln!("usage: native-loader.exe <target-pid> <bootstrap-dll-path>");
        return ExitCode::from(2);
    }
    let pid: u32 = match args[1].parse() {
        Ok(p) => p,
        Err(_) => {
            eprintln!("error: invalid PID {:?}", args[1]);
            return ExitCode::from(2);
        }
    };
    let dll_path = &args[2];

    match inject(pid, dll_path) {
        Ok(()) => {
            println!(
                "[native-loader] OK: injected {} into PID {}",
                dll_path, pid
            );
            ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("[native-loader] FAILED: {}", e);
            ExitCode::from(1)
        }
    }
}

fn inject(pid: u32, dll_path: &str) -> Result<(), String> {
    let wide_path: Vec<u16> = OsStr::new(dll_path)
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let path_bytes = wide_path.len() * std::mem::size_of::<u16>();

    let access = PROCESS_CREATE_THREAD
        | PROCESS_QUERY_INFORMATION
        | PROCESS_VM_OPERATION
        | PROCESS_VM_WRITE
        | PROCESS_VM_READ;

    let h_process = unsafe { OpenProcess(access, 0, pid) };
    if h_process == 0 {
        return Err(format!(
            "OpenProcess(pid={}) failed: GetLastError={}",
            pid,
            unsafe { GetLastError() }
        ));
    }

    // From here on, any error path must close handles + free remote alloc.
    let result = inject_inner(h_process, &wide_path, path_bytes);

    unsafe { CloseHandle(h_process) };
    result
}

fn inject_inner(h_process: HANDLE, wide_path: &[u16], path_bytes: usize) -> Result<(), String> {
    // Step 1: VirtualAllocEx in target for the path string.
    let remote_buf = unsafe {
        VirtualAllocEx(
            h_process,
            ptr::null(),
            path_bytes,
            MEM_COMMIT | MEM_RESERVE,
            PAGE_READWRITE,
        )
    };
    if remote_buf.is_null() {
        return Err(format!("VirtualAllocEx failed: GetLastError={}", unsafe {
            GetLastError()
        }));
    }

    let result = (|| {
        // Step 2: WriteProcessMemory the path bytes into the remote buffer.
        let mut written: usize = 0;
        let ok = unsafe {
            WriteProcessMemory(
                h_process,
                remote_buf,
                wide_path.as_ptr() as *const c_void,
                path_bytes,
                &mut written,
            )
        };
        if ok == 0 || written != path_bytes {
            return Err(format!(
                "WriteProcessMemory failed: ok={}, written={}/{}, GetLastError={}",
                ok,
                written,
                path_bytes,
                unsafe { GetLastError() }
            ));
        }

        // Step 3: Resolve LoadLibraryW in our own kernel32 — same VA in target.
        let kernel32_name: Vec<u16> = OsStr::new("kernel32.dll")
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let kernel32 = unsafe { GetModuleHandleW(kernel32_name.as_ptr()) };
        if kernel32 == 0 {
            return Err(format!(
                "GetModuleHandleW(kernel32.dll) failed: GetLastError={}",
                unsafe { GetLastError() }
            ));
        }
        let load_library_w =
            unsafe { GetProcAddress(kernel32, b"LoadLibraryW\0".as_ptr()) };
        let load_library_w = match load_library_w {
            Some(addr) => addr,
            None => {
                return Err(format!(
                    "GetProcAddress(LoadLibraryW) failed: GetLastError={}",
                    unsafe { GetLastError() }
                ));
            }
        };

        // Step 4: CreateRemoteThread → LoadLibraryW(remote_buf).
        // Safety: LoadLibraryW has the right signature
        // (LPTHREAD_START_ROUTINE = DWORD(*)(LPVOID)).
        let start_routine: unsafe extern "system" fn(*mut c_void) -> u32 =
            unsafe { std::mem::transmute(load_library_w) };
        let h_thread = unsafe {
            CreateRemoteThread(
                h_process,
                ptr::null(),
                0,
                Some(start_routine),
                remote_buf,
                0,
                ptr::null_mut(),
            )
        };
        if h_thread == 0 {
            return Err(format!(
                "CreateRemoteThread failed: GetLastError={}",
                unsafe { GetLastError() }
            ));
        }

        // Step 5: Wait for the remote thread to finish — that means
        // LoadLibraryW returned, which means DllMain ran (and either
        // succeeded or returned FALSE).
        let wait = unsafe { WaitForSingleObject(h_thread, INFINITE) };
        unsafe { CloseHandle(h_thread) };
        if wait != WAIT_OBJECT_0 {
            return Err(format!(
                "WaitForSingleObject result=0x{:x} (expected WAIT_OBJECT_0=0x0)",
                wait
            ));
        }

        Ok(())
    })();

    // Always free the remote buffer.
    unsafe {
        VirtualFreeEx(h_process, remote_buf, 0, MEM_RELEASE);
    }

    result
}
