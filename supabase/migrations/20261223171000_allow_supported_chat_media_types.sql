-- Keep chat-media private and retain its 50 MB limit, but allow common document,
-- image, audio, video, and other file MIME types supported by the app's file picker.
update storage.buckets
set allowed_mime_types = null
where id = 'chat-media';
