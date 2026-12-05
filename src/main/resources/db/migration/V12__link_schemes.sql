-- Links are rendered as href, so only http(s) may be stored (WebUrl checks the full rules in the app).
-- NOT VALID: new and updated rows are checked; rows already stored are left alone and filtered when read.
ALTER TABLE problem ADD CONSTRAINT ck_problem_url_scheme
    CHECK (url IS NULL OR url = '' OR url ~* '^https?://') NOT VALID;
ALTER TABLE lecture ADD CONSTRAINT ck_lecture_video_url_scheme
    CHECK (video_url IS NULL OR video_url = '' OR video_url ~* '^https?://') NOT VALID;
