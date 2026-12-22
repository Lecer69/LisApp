//! Shared phone-PC chat state: deduplication, offline merge and deletion tombstones.

use crate::protocol::{ChatMessage, Message};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

pub const MAX_BODY_LEN: usize = 16 * 1024;
pub const MAX_MESSAGES: usize = 300;
pub const MAX_DELETED: usize = 600;
const MAX_ID_LEN: usize = 128;
const MAX_SYNC_JSON_LEN: usize = 800 * 1024;

pub fn new_id(sent_at_ms: i64) -> String {
    format!("{sent_at_ms:013}-{}", hex::encode(rand::random::<[u8; 6]>()))
}

pub fn is_valid_message(message: &ChatMessage) -> bool {
    !message.id.is_empty()
        && message.id.len() <= MAX_ID_LEN
        && !message.body.trim().is_empty()
        && message.body.len() <= MAX_BODY_LEN
}

pub struct SyncResult {
    pub changed: bool,
    pub added: Vec<ChatMessage>,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Default)]
pub struct ChatHistory {
    #[serde(default)]
    pub messages: Vec<ChatMessage>,
    #[serde(default)]
    pub deleted: Vec<String>,
}

impl ChatHistory {
    pub fn sanitize(&mut self) {
        let mut deleted_set = HashSet::new();
        self.deleted.retain(|id| !id.is_empty() && id.len() <= MAX_ID_LEN && deleted_set.insert(id.clone()));
        let mut seen = HashSet::new();
        self.messages.retain(|m| is_valid_message(m) && !deleted_set.contains(&m.id) && seen.insert(m.id.clone()));
        self.trim();
    }

    pub fn append_local(&mut self, from_phone: bool, body: String, sent_at_ms: i64) -> Result<ChatMessage, String> {
        if body.trim().is_empty() {
            return Err("Message can't be empty".to_string());
        }
        if body.len() > MAX_BODY_LEN {
            return Err("Message is too long".to_string());
        }
        let message = ChatMessage { id: new_id(sent_at_ms), from_phone, body, sent_at_ms };
        self.messages.push(message.clone());
        self.trim();
        Ok(message)
    }

    pub fn receive_message(&mut self, message: ChatMessage) -> bool {
        if !is_valid_message(&message) {
            return false;
        }
        if self.deleted.iter().any(|id| id == &message.id) || self.messages.iter().any(|m| m.id == message.id) {
            return false;
        }
        self.messages.push(message);
        self.trim();
        true
    }

    pub fn delete_ids(&mut self, ids: &[String]) -> bool {
        let mut changed = false;
        let mut deleted_set: HashSet<String> = self.deleted.iter().cloned().collect();
        for id in ids {
            if id.is_empty() || id.len() > MAX_ID_LEN {
                continue;
            }
            if deleted_set.insert(id.clone()) {
                self.deleted.push(id.clone());
                changed = true;
            }
        }
        let before = self.messages.len();
        self.messages.retain(|m| !deleted_set.contains(&m.id));
        if self.messages.len() != before {
            changed = true;
        }
        self.trim_deleted();
        changed
    }

    pub fn clear(&mut self) -> Vec<String> {
        let ids: Vec<String> = self.messages.iter().map(|m| m.id.clone()).collect();
        self.delete_ids(&ids);
        ids
    }

    pub fn merge_sync(&mut self, remote_messages: Vec<ChatMessage>, remote_deleted: Vec<String>) -> SyncResult {
        let mut changed = self.delete_ids(&remote_deleted);
        let deleted_set: HashSet<&str> = self.deleted.iter().map(String::as_str).collect();
        let mut known_ids: HashSet<String> = self.messages.iter().map(|m| m.id.clone()).collect();

        let mut incoming: Vec<ChatMessage> = remote_messages
            .into_iter()
            .filter(|m| is_valid_message(m) && !deleted_set.contains(m.id.as_str()) && known_ids.insert(m.id.clone()))
            .collect();
        incoming.sort_by(|a, b| a.sent_at_ms.cmp(&b.sent_at_ms).then_with(|| a.id.cmp(&b.id)));

        for message in &incoming {
            let pos = self
                .messages
                .iter()
                .rposition(|existing| existing.sent_at_ms <= message.sent_at_ms)
                .map_or(0, |index| index + 1);
            self.messages.insert(pos, message.clone());
        }
        self.trim();

        let surviving: HashSet<&str> = self.messages.iter().map(|m| m.id.as_str()).collect();
        let added: Vec<ChatMessage> = incoming.into_iter().filter(|m| surviving.contains(m.id.as_str())).collect();
        if !added.is_empty() {
            changed = true;
        }
        SyncResult { changed, added }
    }

    pub fn sync_message(&self) -> Message {
        let mut messages = self.messages.clone();
        let deleted = self.deleted.clone();
        loop {
            let candidate = Message::ChatSync { messages: messages.clone(), deleted: deleted.clone() };
            let len = serde_json::to_vec(&candidate).map_or(usize::MAX, |bytes| bytes.len());
            if len <= MAX_SYNC_JSON_LEN || messages.is_empty() {
                return candidate;
            }
            let drop = (messages.len() / 4).max(1);
            messages.drain(..drop);
        }
    }

    fn trim(&mut self) {
        if self.messages.len() > MAX_MESSAGES {
            let extra = self.messages.len() - MAX_MESSAGES;
            self.messages.drain(..extra);
        }
        self.trim_deleted();
    }

    fn trim_deleted(&mut self) {
        if self.deleted.len() > MAX_DELETED {
            let extra = self.deleted.len() - MAX_DELETED;
            self.deleted.drain(..extra);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn msg(id: &str, from_phone: bool, body: &str, sent_at_ms: i64) -> ChatMessage {
        ChatMessage { id: id.into(), from_phone, body: body.into(), sent_at_ms }
    }

    #[test]
    fn rejects_empty_and_oversized_messages() {
        let mut chat = ChatHistory::default();
        assert!(chat.append_local(false, "   \n ".into(), 100).is_err());
        assert!(chat.append_local(false, "a".repeat(MAX_BODY_LEN + 1), 100).is_err());
        let ok = chat.append_local(false, "https://example.com 🔥".into(), 100).unwrap();
        assert_eq!(chat.messages, vec![ok]);
    }

    #[test]
    fn deduplicates_and_respects_tombstones() {
        let mut chat = ChatHistory::default();
        let m = msg("1", true, "hello 👋", 10);
        assert!(chat.receive_message(m.clone()));
        assert!(!chat.receive_message(m.clone()));
        assert!(chat.delete_ids(&["1".into()]));
        assert!(chat.messages.is_empty());
        assert!(!chat.receive_message(m));
    }

    #[test]
    fn offline_sync_merges_chronologically_and_propagates_clears() {
        let mut pc = ChatHistory::default();
        let mut phone = ChatHistory::default();

        let m1 = msg("0001-a", true, "from phone", 1000);
        let m2 = msg("0002-b", false, "from pc", 2000);
        assert!(pc.receive_message(m1.clone()));
        assert!(phone.receive_message(m1.clone()));
        assert!(pc.receive_message(m2.clone()));
        assert!(phone.receive_message(m2.clone()));

        // While offline, PC clears old history, while phone sends m3
        let cleared = pc.clear();
        assert_eq!(cleared, vec!["0001-a", "0002-b"]);
        let m3 = msg("0003-c", true, "sent offline https://archlinux.org", 3000);
        assert!(phone.receive_message(m3.clone()));

        let pc_sync = pc.merge_sync(phone.messages.clone(), phone.deleted.clone());
        let phone_sync = phone.merge_sync(pc.messages.clone(), pc.deleted.clone());

        assert!(pc_sync.changed);
        assert_eq!(pc_sync.added, vec![m3.clone()]);
        assert!(phone_sync.changed);
        assert!(phone_sync.added.is_empty());
        assert_eq!(pc.messages, vec![m3.clone()]);
        assert_eq!(phone.messages, vec![m3]);
    }

    #[test]
    fn offline_messages_insert_in_timestamp_order_without_breaking_live_order() {
        let mut chat = ChatHistory::default();
        // Slight clock skew in live chat: m1 arrived first even though its timestamp was 1005
        let m1 = msg("1", true, "first", 1005);
        let m2 = msg("2", false, "reply", 1001);
        assert!(chat.receive_message(m1.clone()));
        assert!(chat.receive_message(m2.clone()));

        let m0 = msg("0", true, "earlier", 500);
        let m3 = msg("3", true, "later", 2000);
        let res = chat.merge_sync(vec![m3.clone(), m0.clone(), m1.clone()], vec![]);
        assert_eq!(res.added, vec![m0.clone(), m3.clone()]);
        assert_eq!(chat.messages, vec![m0, m1, m2, m3]);
    }

    #[test]
    fn sync_message_caps_total_json_size() {
        let mut chat = ChatHistory::default();
        let big = "x".repeat(MAX_BODY_LEN);
        for i in 0..80 {
            chat.messages.push(msg(&format!("{i:04}"), i % 2 == 0, &big, i as i64));
        }
        let frame = chat.sync_message();
        let bytes = serde_json::to_vec(&frame).unwrap();
        assert!(bytes.len() <= MAX_SYNC_JSON_LEN);
    }
}
