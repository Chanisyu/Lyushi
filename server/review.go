package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
)

type reviewGroup struct {
	Kind  string           `json:"kind"`
	ID    string           `json:"id"`
	Heads []map[string]any `json:"heads"`
}

// 只有尚未归并的业务头版本可选择。导入及已经处理的历史档案没有恢复计时按钮。
func (s *Service) reviewGroups() ([]reviewGroup, error) {
	rows, err := s.db.Query(`SELECT h.kind,h.entity_id,v.operation FROM heads h JOIN versions v ON v.id=h.version
		WHERE h.kind!='archive' AND EXISTS(SELECT 1 FROM heads other WHERE other.kind=h.kind AND other.entity_id=h.entity_id AND other.version<>h.version)
		ORDER BY h.kind,h.entity_id,h.version`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	groups := []reviewGroup{}
	for rows.Next() {
		var kind, id, raw string
		if err = rows.Scan(&kind, &id, &raw); err != nil {
			return nil, err
		}
		var op Operation
		decoder := json.NewDecoder(strings.NewReader(raw))
		decoder.UseNumber()
		if err = decoder.Decode(&op); err != nil {
			return nil, err
		}
		if len(groups) == 0 || groups[len(groups)-1].Kind != kind || groups[len(groups)-1].ID != id {
			groups = append(groups, reviewGroup{Kind: kind, ID: id})
		}
		last := &groups[len(groups)-1]
		last.Heads = append(last.Heads, op.Entity)
	}
	return groups, rows.Err()
}

func (s *Service) reviewItems() ([]map[string]any, []map[string]any, error) {
	records, err := s.current("record", false)
	if err != nil {
		return nil, nil, err
	}
	books, err := s.current("ledger", false)
	if err != nil {
		return nil, nil, err
	}
	tags, err := s.current("tag", false)
	if err != nil {
		return nil, nil, err
	}
	live := map[string]bool{}
	for _, book := range books {
		live[book["id"].(string)] = true
	}
	liveParents := map[string]bool{}
	for _, tag := range tagSiblings(tags, "") {
		liveParents[tag["id"].(string)] = true
	}
	active, orphans := []map[string]any{}, []map[string]any{}
	for _, record := range records {
		if !live[record["ledgerId"].(string)] {
			orphans = append(orphans, map[string]any{"kind": "record", "entity": record})
		}
		if record["ended"] == nil {
			active = append(active, record)
		}
	}
	for _, tag := range tags {
		if parent, ok := tag["parentId"].(string); ok && !liveParents[parent] {
			orphans = append(orphans, map[string]any{"kind": "tag", "entity": tag})
		}
	}
	if len(active) < 2 {
		active = []map[string]any{}
	}
	return active, orphans, nil
}

func reviewVersions(heads []map[string]any) []string {
	result := make([]string, 0, len(heads))
	for _, head := range heads {
		result = append(result, head["version"].(string))
	}
	slices.Sort(result)
	return result
}

// 归档与统一版本同一事务提交。重复归档先核对内容标识，保留已写入的档案。
func (s *Service) reviewArchive(kind string, entities []map[string]any) ([]Operation, error) {
	result := []Operation{}
	seen := map[string]bool{}
	for _, entity := range entities {
		content := map[string]any{"kind": kind, "entity": entity, "archived": true}
		raw, _ := json.Marshal(content)
		id := tokenHash(string(raw))
		if seen[id] {
			continue
		}
		seen[id] = true
		heads, err := s.headsFor("archive", id)
		if err != nil {
			return nil, err
		}
		if len(heads) > 0 {
			continue
		}
		version := randomID()
		result = append(result, Operation{ID: version, Kind: "archive", EntityID: id, Parents: []string{}, Entity: map[string]any{
			"id": id, "version": version, "revision": json.Number("1"), "deleted": false, "content": content,
		}})
	}
	return result, nil
}

// 显式核对独立于日常表单。按本页所见版本提交，过时的选择不会覆盖正在变化的任务。
func (s *Service) resolveReview(actor string, command WebCommand) error {
	kind := command.Kind
	if kind != "record" && kind != "tag" && kind != "ledger" {
		return errors.New("核对类型无效")
	}
	heads, err := s.headsFor(kind, command.ID)
	if err != nil {
		return err
	}
	var chosen map[string]any
	for _, head := range heads {
		if head["version"] == command.Expected {
			chosen = head
		}
	}
	if chosen == nil {
		return errors.New("核对项已变化，请刷新页面")
	}
	parents := reviewVersions(heads)
	expected := slices.Clone(command.ReviewVersions)
	slices.Sort(expected)
	remove := command.Action != "review_version"
	if !remove {
		if len(heads) < 2 || !slices.Equal(parents, expected) {
			return errors.New("并发版本已变化，请刷新页面")
		}
	} else {
		if len(heads) != 1 {
			return errors.New("请先核对该项的多个版本")
		}
		active, orphans, err := s.reviewItems()
		if err != nil {
			return err
		}
		found := false
		if command.Action == "review_active" && kind == "record" && len(active) > 1 && slices.Equal(reviewVersions(active), expected) {
			for _, item := range active {
				if item["id"] == command.ID && item["version"] == command.Expected {
					found = true
				}
			}
		}
		if command.Action == "review_orphan" {
			for _, item := range orphans {
				entity := item["entity"].(map[string]any)
				if item["kind"] == kind && entity["id"] == command.ID && entity["version"] == command.Expected {
					found = true
				}
			}
		}
		if !found {
			return errors.New("核对范围已变化，请刷新页面")
		}
	}
	operations, err := s.reviewArchive(kind, heads)
	if err != nil {
		return err
	}
	version := randomID()
	merged := map[string]any{}
	for key, value := range chosen {
		merged[key] = value
	}
	revision, _ := number(chosen["revision"])
	merged["version"], merged["revision"] = version, json.Number(fmt.Sprint(revision+1))
	if remove {
		merged["deleted"] = true
	}
	operations = append(operations, Operation{ID: version, Kind: kind, EntityID: command.ID, Parents: parents, Entity: merged})
	return s.applyWeb(actor, operations)
}
