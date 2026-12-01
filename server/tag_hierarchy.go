package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"sort"
	"strconv"
	"unicode/utf16"
)

// 一级标签沿用原来的名称散列。二级标签加入父编号，同名子标签可属于不同分组。
func tagEntityID(name, parent string) string {
	if parent == "" {
		return tokenHash(name)
	}
	return "sub-" + tokenHash(strconv.Itoa(len(parent))+":"+parent+":"+name)
}

// 位置缺省时沿用名称顺序。并发产生相同位置时以名称和编号稳定排序。
func tagPosition(tag map[string]any) int64 {
	if value, ok := number(tag["position"]); ok && value > 0 {
		return value
	}
	return 9007199254740992
}

func tagSiblings(tags []map[string]any, parent string) []map[string]any {
	result := []map[string]any{}
	for _, tag := range tags {
		if value, _ := tag["parentId"].(string); value == parent {
			result = append(result, tag)
		}
	}
	sort.Slice(result, func(i, j int) bool {
		a, b := result[i], result[j]
		if first, second := tagPosition(a), tagPosition(b); first != second {
			return first < second
		}
		if first, second := a["name"].(string), b["name"].(string); first != second {
			// 对齐 Qt、Android 和网页的 UTF-16 顺序，包括包含表情或生僻字的标签。
			return slices.Compare(utf16.Encode([]rune(first)), utf16.Encode([]rune(second))) < 0
		}
		return a["id"].(string) < b["id"].(string)
	})
	return result
}

// 排序请求携带用户看到的全部同级编号及版本，避免从网页过期视图覆盖其他设备的编辑。
type tagRevision struct {
	ID      string `json:"id"`
	Version string `json:"version"`
}

func (s *Service) orderTags(actor, parent string, sequence []tagRevision) error {
	tags, err := s.current("tag", false)
	if err != nil {
		return err
	}
	if parent != "" {
		found := false
		for _, root := range tagSiblings(tags, "") {
			if root["id"] == parent {
				found = true
				break
			}
		}
		if !found {
			return errors.New("一级标签已被删除，请刷新")
		}
	}
	siblings := tagSiblings(tags, parent)
	if len(sequence) != len(siblings) {
		return errors.New("本组标签已变化，请刷新后重新排序")
	}
	byID := make(map[string]map[string]any, len(siblings))
	for _, tag := range siblings {
		byID[tag["id"].(string)] = tag
	}
	operations := []Operation{}
	for i, item := range sequence {
		tag := byID[item.ID]
		if tag == nil || tag["version"] != item.Version {
			return errors.New("本组标签已变化，请刷新后重新排序")
		}
		delete(byID, item.ID)
		if tagPosition(tag) == int64(i+1) {
			continue
		}
		// 使用与一般网页编辑相同的版本校验，全部变更一次提交。
		tag["position"] = json.Number(strconv.Itoa(i + 1))
		op, err := s.prepare("tag", tag, item.Version, false)
		if err != nil {
			return err
		}
		operations = append(operations, op)
	}
	if len(operations) == 0 {
		return nil
	}
	if err = s.applyWeb(actor, operations); err != nil {
		return fmt.Errorf("排序未提交: %w", err)
	}
	return nil
}
