package main

import (
	"encoding/json"
	"testing"
)

func TestTagHierarchyAndOrdering(t *testing.T) {
	s := testService(t)
	add := func(name, parent string) map[string]any {
		t.Helper()
		entity := map[string]any{"name": name}
		if parent != "" {
			entity["parentId"] = parent
		}
		op, err := s.prepare("tag", entity, "", false)
		if err != nil {
			t.Fatal(err)
		}
		if err = s.applyWeb("test", []Operation{op}); err != nil {
			t.Fatal(err)
		}
		return op.Entity
	}
	study := add("学习", "")["id"].(string)
	other := add("项目", "")["id"].(string)
	professional := add("专业", study)
	add("语言", study)
	if add("专业", other)["id"] == professional["id"] {
		t.Fatal("children in different groups shared identity")
	}
	if _, err := s.prepare("tag", map[string]any{"name": "错误级别", "parentId": professional["id"]}, "", false); err == nil {
		t.Fatal("third level accepted")
	}
	tags, err := s.current("tag", false)
	if err != nil {
		t.Fatal(err)
	}
	group := tagSiblings(tags, study)
	reordered := []tagRevision{{ID: group[1]["id"].(string), Version: group[1]["version"].(string)}, {ID: group[0]["id"].(string), Version: group[0]["version"].(string)}}
	if err = s.orderTags("test", study, reordered); err != nil {
		t.Fatal(err)
	}
	if err = s.orderTags("test", study, reordered); err == nil {
		t.Fatal("stale tag order overwrote current data")
	}
	tags, err = s.current("tag", false)
	if err != nil {
		t.Fatal(err)
	}
	if tagSiblings(tags, study)[0]["id"] != reordered[0].ID || tagSiblings(tags, other)[0]["position"] != nil {
		t.Fatal("reorder leaked outside sibling group")
	}
	entry := recordOp("hierarchy-record", "", json.Number("1700000001000"))
	entry.Entity["tag"], entry.Entity["childTag"] = "学习", "专业"
	send(t, s, 0, ledgerOp("book-version", "", "账本"), entry)
	backup, err := s.exportWeb()
	if err != nil || backup["formatVersion"] != 4 {
		t.Fatalf("hierarchical backup unavailable: %v", err)
	}
	records, err := s.current("record", false)
	if err != nil || records[0]["tag"] != "学习" || records[0]["childTag"] != "专业" {
		t.Fatalf("incorrect saved hierarchy: %v", err)
	}
}

func TestStartupConflictsCanBeResolvedInConsole(t *testing.T) {
	s := testService(t)
	a := recordOp("active-original", "", nil)
	b := recordOp("active-local", "", nil)
	b.EntityID = "second-entry"
	b.Entity["id"] = b.EntityID
	b.Entity["task"] = "开屏开始的任务"
	send(t, s, 0, ledgerOp("book-version", "", "账本"), a, b)
	active, _, err := s.reviewItems()
	if err != nil || len(active) != 2 {
		t.Fatalf("parallel timers missing in console: %v", err)
	}
	command := WebCommand{Action: "review_active", Kind: "record", ID: b.EntityID, Expected: b.ID, ReviewVersions: []string{b.ID}}
	if err = s.resolveReview("test", command); err == nil {
		t.Fatal("stale set accepted")
	}
	command.ReviewVersions = reviewVersions(active)
	if err = s.resolveReview("test", command); err != nil {
		t.Fatal(err)
	}
	remaining, err := s.current("record", false)
	if err != nil || len(remaining) != 1 || remaining[0]["id"] != a.EntityID || remaining[0]["ended"] != nil {
		t.Fatal("wrong timer remained active")
	}
	history, err := s.conflictContents()
	if err != nil || len(history) != 1 || history[0]["entity"].(map[string]any)["task"] != "开屏开始的任务" {
		t.Fatal("original active snapshot was lost")
	}
	remote := recordOp("remote-edit", a.ID, json.Number("1700000001000"))
	local := recordOp("local-edit", a.ID, json.Number("1700000001100"))
	send(t, s, 0, remote, local)
	groups, err := s.reviewGroups()
	if err != nil || len(groups) != 1 || len(groups[0].Heads) != 2 {
		t.Fatalf("branch collision missing: %v", err)
	}
	command = WebCommand{Action: "review_version", Kind: "record", ID: a.EntityID, Expected: remote.ID, ReviewVersions: reviewVersions(groups[0].Heads)}
	if err = s.resolveReview("test", command); err != nil {
		t.Fatal(err)
	}
	remaining, err = s.current("record", false)
	if err != nil || len(remaining) != 1 || remaining[0]["ended"] != remote.Entity["ended"] {
		t.Fatal("selected version not projected")
	}
	if err = s.resolveReview("test", command); err == nil {
		t.Fatal("already resolved version was accepted")
	}
}
