//! Per-phone chat history stored privately on this PC.

use lis_core::chat::ChatHistory;
use lis_core::identity::write_private;
use lis_core::protocol::{ChatMessage, Message};
use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;

pub struct ChatStore {
    path: PathBuf,
    chats: Mutex<HashMap<String, ChatHistory>>,
}

impl ChatStore {
    pub fn load(path: PathBuf) -> Self {
        let mut chats: HashMap<String, ChatHistory> = fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default();
        for history in chats.values_mut() {
            history.sanitize();
        }
        Self { path, chats: Mutex::new(chats) }
    }

    pub fn messages(&self, fingerprint: &str) -> Vec<ChatMessage> {
        self.chats.lock().unwrap().get(fingerprint).map_or_else(Vec::new, |h| h.messages.clone())
    }

    pub fn sync_message(&self, fingerprint: &str) -> Message {
        self.chats.lock().unwrap().get(fingerprint).map_or_else(
            || Message::ChatSync { messages: Vec::new(), deleted: Vec::new() },
            ChatHistory::sync_message,
        )
    }

    pub fn append_local(&self, fingerprint: &str, body: String, sent_at_ms: i64) -> Result<ChatMessage, String> {
        let mut chats = self.chats.lock().unwrap();
        let history = chats.entry(fingerprint.to_string()).or_default();
        let message = history.append_local(false, body, sent_at_ms)?;
        self.save(&chats);
        Ok(message)
    }

    pub fn receive_message(&self, fingerprint: &str, message: ChatMessage) -> bool {
        let mut chats = self.chats.lock().unwrap();
        let history = chats.entry(fingerprint.to_string()).or_default();
        if !history.receive_message(message) {
            return false;
        }
        self.save(&chats);
        true
    }

    pub fn delete_one(&self, fingerprint: &str, id: &str) -> Option<Vec<ChatMessage>> {
        self.delete_ids(fingerprint, &[id.to_string()])
    }

    pub fn delete_ids(&self, fingerprint: &str, ids: &[String]) -> Option<Vec<ChatMessage>> {
        let mut chats = self.chats.lock().unwrap();
        let history = chats.entry(fingerprint.to_string()).or_default();
        if !history.delete_ids(ids) {
            return None;
        }
        let messages = history.messages.clone();
        self.save(&chats);
        Some(messages)
    }

    pub fn clear(&self, fingerprint: &str) -> (Vec<String>, Vec<ChatMessage>) {
        let mut chats = self.chats.lock().unwrap();
        let history = chats.entry(fingerprint.to_string()).or_default();
        let ids = history.clear();
        let messages = history.messages.clone();
        if !ids.is_empty() {
            self.save(&chats);
        }
        (ids, messages)
    }

    pub fn merge_sync(&self, fingerprint: &str, messages: Vec<ChatMessage>, deleted: Vec<String>) -> Option<(Vec<ChatMessage>, Vec<ChatMessage>)> {
        let mut chats = self.chats.lock().unwrap();
        let history = chats.entry(fingerprint.to_string()).or_default();
        let result = history.merge_sync(messages, deleted);
        if !result.changed {
            return None;
        }
        let all = history.messages.clone();
        self.save(&chats);
        Some((all, result.added))
    }

    pub fn forget(&self, fingerprint: &str) {
        let mut chats = self.chats.lock().unwrap();
        if chats.remove(fingerprint).is_some() {
            self.save(&chats);
        }
    }

    fn save(&self, chats: &HashMap<String, ChatHistory>) {
        if let Some(parent) = self.path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        match serde_json::to_vec(chats) {
            Ok(bytes) => {
                if let Err(error) = write_private(&self.path, &bytes) {
                    eprintln!("lis-daemon: can't save chat history: {error}");
                }
            }
            Err(error) => eprintln!("lis-daemon: can't encode chat history: {error}"),
        }
    }
}
