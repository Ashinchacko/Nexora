package nexora

import (
	"context"
	"encoding/json"
	"encoding/xml"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const archNewsFeed = "https://archlinux.org/feeds/news/"
const archSecurityFeed = "https://security.archlinux.org/all.json"

type archAdvisory struct {
	Name     string   `json:"name"`
	Packages []string `json:"packages"`
	Fixed    string   `json:"fixed"`
	Severity string   `json:"severity"`
	Status   string   `json:"status"`
	Issues   []string `json:"issues"`
}

var archCVE = regexp.MustCompile(`^CVE-[0-9]{4}-[0-9]{4,}$`)
var archAVG = regexp.MustCompile(`^AVG-[1-9][0-9]*$`)

func unavailableArchSecurity() archUpdateSecurity {
	return archUpdateSecurity{Status: "unavailable", Fixed: []archVulnerability{},
		Unfixed: []archVulnerability{}, Unknown: []archVulnerability{}}
}

func retainArchSecurity(fresh, previous archUpdateSecurity, now time.Time) archUpdateSecurity {
	if fresh.Status == "available" {
		fresh.CheckedAt = &now
	} else if previous.CheckedAt != nil {
		previous.Status = "stale"
		return previous
	}
	return fresh
}

func (m *archUpdateMonitor) security(ctx context.Context, packages []archPackageUpdate) archUpdateSecurity {
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	if m.tracker == nil {
		return unavailableArchSecurity()
	}
	body, err := m.tracker(ctx)
	var records []json.RawMessage
	if err != nil || json.Unmarshal(body, &records) != nil || len(records) == 0 {
		return unavailableArchSecurity()
	}
	tracker, err := os.CreateTemp("", "nexora-arch-security-")
	if err != nil {
		return unavailableArchSecurity()
	}
	defer os.Remove(tracker.Name())
	_, writeErr := tracker.Write(body)
	if closeErr := tracker.Close(); writeErr != nil || closeErr != nil {
		return unavailableArchSecurity()
	}
	output, _, code := m.run(ctx, nil, "/usr/bin/arch-audit", "--json", "--show-testing", "--color", "never",
		"--source", tracker.Name())
	var advisories []archAdvisory
	if code != 0 || json.Unmarshal(output, &advisories) != nil || advisories == nil || len(advisories) > 4096 {
		return unavailableArchSecurity()
	}
	output, _, code = m.run(ctx, nil, "/usr/bin/pacman", "-Q")
	if code != 0 {
		return unavailableArchSecurity()
	}
	installed := make(map[string]string)
	for _, line := range strings.Split(strings.TrimSpace(string(output)), "\n") {
		fields := strings.Fields(line)
		if len(fields) != 2 || !archPackageName.MatchString(fields[0]) || !archVersion.MatchString(fields[1]) {
			return unavailableArchSecurity()
		}
		installed[fields[0]] = fields[1]
	}
	index := make(map[string]int, len(packages))
	for i, pkg := range packages {
		index[pkg.Name] = i
	}
	fixed := map[string]archVulnerability{}
	unfixed := map[string]archVulnerability{}
	unknown := map[string]archVulnerability{}
	type comparison struct {
		order int
		valid bool
	}
	compared := make(map[[2]string]comparison)
	compare := func(left, right string) comparison {
		key := [2]string{left, right}
		if result, ok := compared[key]; ok {
			return result
		}
		output, _, code := m.run(ctx, nil, "/usr/bin/vercmp", left, right)
		order, err := strconv.Atoi(strings.TrimSpace(string(output)))
		result := comparison{order, code == 0 && err == nil}
		compared[key] = result
		return result
	}
	for _, advisory := range advisories {
		if len(advisory.Packages) == 0 || (advisory.Fixed != "" && !archVersion.MatchString(advisory.Fixed)) {
			return unavailableArchSecurity()
		}
		for _, name := range advisory.Packages {
			if !archPackageName.MatchString(name) {
				return unavailableArchSecurity()
			}
			version := installed[name]
			if version == "" {
				continue
			}
			group := unfixed
			if strings.EqualFold(advisory.Status, "unknown") {
				group = unknown
			} else if advisory.Fixed != "" {
				current := compare(version, advisory.Fixed)
				switch {
				case !current.valid:
					group = unknown
				case current.order >= 0:
					continue
				case packages == nil:
					group = unknown
				default:
					if i, exists := index[name]; exists {
						candidate := compare(packages[i].AvailableVersion, advisory.Fixed)
						switch {
						case !candidate.valid || packages[i].InstalledVersion != version:
							group = unknown
						case candidate.order >= 0:
							group = fixed
						}
					}
				}
			}
			addArchVulnerability(group, name, version, advisory)
		}
	}
	if ctx.Err() != nil {
		return unavailableArchSecurity()
	}
	for name, advisory := range fixed {
		pkg := &packages[index[name]]
		pkg.SecurityFix, pkg.Severity, pkg.CVEs = true, advisory.Severity, advisory.CVEs
	}
	count := len(fixed)
	result := archUpdateSecurity{Status: "available", FixCount: &count, Fixed: sortedArchVulnerabilities(fixed),
		Unfixed: sortedArchVulnerabilities(unfixed), Unknown: sortedArchVulnerabilities(unknown)}
	if packages == nil {
		result.FixCount = nil
	}
	return result
}

func sortedArchVulnerabilities(group map[string]archVulnerability) []archVulnerability {
	result := make([]archVulnerability, 0, len(group))
	for _, advisory := range group {
		result = append(result, advisory)
	}
	slices.SortFunc(result, func(a, b archVulnerability) int { return strings.Compare(a.Name, b.Name) })
	return result
}

func addArchVulnerability(group map[string]archVulnerability, name, installed string, advisory archAdvisory) {
	const maxCVEs = 50
	entry, alreadyReported := group[name]
	entry.Name = name
	entry.InstalledVersion = installed
	severity := []string{"", "Low", "Medium", "High", "Critical"}
	if !alreadyReported || slices.Index(severity, advisory.Severity) > slices.Index(severity, entry.Severity) {
		entry.Severity = advisory.Severity
		if advisory.Fixed != "" {
			entry.FixedVersion = advisory.Fixed
		}
		if archAVG.MatchString(advisory.Name) {
			entry.AdvisoryURL = "https://security.archlinux.org/" + advisory.Name
		}
	}
	for _, cve := range advisory.Issues {
		if len(entry.CVEs) >= maxCVEs {
			break
		}
		if len(cve) <= 32 && archCVE.MatchString(cve) && !slices.Contains(entry.CVEs, cve) {
			entry.CVEs = append(entry.CVEs, cve)
		}
	}
	group[name] = entry
}

type archUpdateAnnouncement struct {
	Title          string    `json:"title"`
	URL            string    `json:"url"`
	PublishedAt    time.Time `json:"published_at"`
	RequiresReview bool      `json:"requires_review"`
}

type archUpdateNews struct {
	Status    string                   `json:"status"`
	CheckedAt *time.Time               `json:"checked_at,omitempty"`
	Items     []archUpdateAnnouncement `json:"items"`
}

func retainArchNews(fresh, previous archUpdateNews, now time.Time) archUpdateNews {
	if fresh.Status == "available" {
		fresh.CheckedAt = &now
	} else if previous.CheckedAt != nil {
		previous.Status = "stale"
		return previous
	}
	return fresh
}

func unavailableArchNews() archUpdateNews {
	return archUpdateNews{Status: "unavailable", Items: []archUpdateAnnouncement{}}
}

func fetchArchSecurityTracker(ctx context.Context) ([]byte, error) {
	return readArchFeed(ctx, archSecurityFeed, 10<<20)
}

func readArchFeed(ctx context.Context, feed string, maxSize int64) ([]byte, error) {
	client := http.Client{
		Timeout: 12 * time.Second,
		CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	r, err := http.NewRequestWithContext(ctx, http.MethodGet, feed, nil)
	if err != nil {
		return nil, err
	}
	r.Header.Set("User-Agent", "Nexora Arch Updates")
	resp, err := client.Do(r)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, errors.New("Arch feed returned an unexpected HTTP status")
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxSize+1))
	if err != nil || int64(len(body)) > maxSize {
		return nil, errors.New("could not read the Arch feed within its size limit")
	}
	return body, nil
}

func fetchArchUpdateNews(ctx context.Context, now time.Time) archUpdateNews {
	body, err := readArchFeed(ctx, archNewsFeed, 512<<10)
	if err != nil {
		return unavailableArchNews()
	}
	result, err := parseArchUpdateNews(body, now)
	if err != nil {
		return unavailableArchNews()
	}
	return result
}

var manualArchUpdate = regexp.MustCompile(`(?i)manual (intervention|action|step)|(^| )intervention (is )?(required|necessary)|requires? (a )?manual`)

func parseArchUpdateNews(body []byte, now time.Time) (archUpdateNews, error) {
	var feed struct {
		XMLName xml.Name `xml:"rss"`
		Channel *struct {
			Items []struct {
				Title       string `xml:"title"`
				Link        string `xml:"link"`
				Date        string `xml:"pubDate"`
				Description string `xml:"description"`
			} `xml:"item"`
		} `xml:"channel"`
	}
	if err := xml.Unmarshal(body, &feed); err != nil {
		return archUpdateNews{}, err
	}
	if feed.Channel == nil {
		return archUpdateNews{}, errors.New("missing Arch news channel")
	}
	news := archUpdateNews{Status: "available", Items: []archUpdateAnnouncement{}}
	seen := map[string]bool{}
	for _, item := range feed.Channel.Items {
		if len(news.Items) == 12 {
			break
		}
		title := strings.Join(strings.FieldsFunc(item.Title, func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r)
		}), " ")
		if len(title) == 0 || len(title) > 300 || len(item.Link) > 512 ||
			!manualArchUpdate.MatchString(title+" "+item.Description) {
			continue
		}
		link, err := url.Parse(strings.TrimSpace(item.Link))
		if err != nil || link.Scheme != "https" || link.Host != "archlinux.org" || link.User != nil ||
			!strings.HasPrefix(link.Path, "/news/") || link.RawQuery != "" || link.Fragment != "" || seen[link.String()] {
			continue
		}
		published, err := time.Parse(time.RFC1123Z, item.Date)
		if err != nil {
			published, err = time.Parse(time.RFC1123, item.Date)
		}
		if err != nil || published.Before(now.AddDate(0, 0, -120)) || published.After(now.Add(time.Hour)) {
			continue
		}
		seen[link.String()] = true
		news.Items = append(news.Items, archUpdateAnnouncement{
			Title: title, URL: link.String(), PublishedAt: published.UTC(), RequiresReview: true,
		})
	}
	slices.SortFunc(news.Items, func(a, b archUpdateAnnouncement) int { return b.PublishedAt.Compare(a.PublishedAt) })
	return news, nil
}
