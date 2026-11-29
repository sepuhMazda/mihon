package translate

import "testing"

func TestParseSSEChatCompletion(t *testing.T) {
	raw := []byte(
		"data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"```json\\n{\\\"translations\\\":[{\\\"i\\\":0,\\\"t\\\":\\\"Tunggu!\\\"\"},\"finish_reason\":null}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"}]}\\n```\"},\"finish_reason\":null}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
	)

	content, finish, err := parseSSEChatCompletion(raw)
	if err != nil {
		t.Fatalf("parseSSEChatCompletion failed: %v", err)
	}
	if finish != "stop" {
		t.Fatalf("expected finish_reason stop, got %q", finish)
	}
	cleaned := stripJSONFences(content)
	want := `{"translations":[{"i":0,"t":"Tunggu!"}]}`
	if cleaned != want {
		t.Fatalf("cleaned content = %q, want %q", cleaned, want)
	}
}
