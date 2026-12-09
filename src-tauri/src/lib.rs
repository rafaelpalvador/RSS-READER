use std::path::PathBuf;
use tauri::Manager;

fn write_atomic(dir: &PathBuf, name: &str, content: &str) -> Result<(), String> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let tmp = dir.join(format!("{name}.tmp"));
    let dst = dir.join(name);
    std::fs::write(&tmp, content).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, &dst)
        .or_else(|_| {
            std::fs::copy(&tmp, &dst)?;
            let _ = std::fs::remove_file(&tmp);
            Ok::<(), std::io::Error>(())
        })
        .map_err(|e| e.to_string())
}

/// Guarda os títulos para o widget do Android (escrita atómica fora da thread principal).
#[tauri::command]
async fn update_widget(app: tauri::AppHandle, json: String) -> Result<(), String> {
    let dir = app.path().app_data_dir().map_err(|e| e.to_string())?;
    tauri::async_runtime::spawn_blocking(move || write_atomic(&dir, "widget.json", &json))
        .await
        .map_err(|e| e.to_string())?
}

/// Guarda as regras de notificação e feeds para o verificador em segundo plano no Android.
#[tauri::command]
async fn save_notify_config(app: tauri::AppHandle, json: String) -> Result<(), String> {
    let dir = app.path().app_data_dir().map_err(|e| e.to_string())?;
    tauri::async_runtime::spawn_blocking(move || write_atomic(&dir, "notify_config.json", &json))
        .await
        .map_err(|e| e.to_string())?
}

/// Lê os artigos já notificados em segundo plano no Android para sincronizar com o frontend.
#[tauri::command]
async fn load_bg_notified(app: tauri::AppHandle) -> Result<String, String> {
    let dir = app.path().app_data_dir().map_err(|e| e.to_string())?;
    tauri::async_runtime::spawn_blocking(move || {
        let p = dir.join("notified_bg.json");
        Ok(std::fs::read_to_string(p).unwrap_or_else(|_| "[]".to_string()))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        // HTTP: permite ir buscar os feeds RSS sem bloqueios de CORS
        .plugin(tauri_plugin_http::init())
        // Opener: abre os links dos artigos no navegador do sistema
        .plugin(tauri_plugin_opener::init())
        // Notification: notificações nativas no Windows e Android
        .plugin(tauri_plugin_notification::init())
        .invoke_handler(tauri::generate_handler![
            update_widget,
            save_notify_config,
            load_bg_notified
        ])
        .run(tauri::generate_context!())
        .expect("erro ao iniciar o Leitura");
}
