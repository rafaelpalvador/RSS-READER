use tauri::Manager;

/// Guarda os títulos para o widget do Android (escrita atómica fora da thread principal).
#[tauri::command]
async fn update_widget(app: tauri::AppHandle, json: String) -> Result<(), String> {
    let dir = app.path().app_data_dir().map_err(|e| e.to_string())?;
    tauri::async_runtime::spawn_blocking(move || -> Result<(), String> {
        std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
        let tmp = dir.join("widget.json.tmp");
        let dst = dir.join("widget.json");
        std::fs::write(&tmp, json).map_err(|e| e.to_string())?;
        std::fs::rename(&tmp, &dst).or_else(|_| {
            std::fs::copy(&tmp, &dst)?;
            let _ = std::fs::remove_file(&tmp);
            Ok::<(), std::io::Error>(())
        }).map_err(|e| e.to_string())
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
        .invoke_handler(tauri::generate_handler![update_widget])
        .run(tauri::generate_context!())
        .expect("erro ao iniciar o Leitura");
}
