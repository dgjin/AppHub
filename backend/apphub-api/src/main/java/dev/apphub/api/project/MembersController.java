package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/members")
public class MembersController {
    private final MemberService members;

    public MembersController(MemberService members) {
        this.members = members;
    }

    @GetMapping
    ResponseEntity<MemberService.MemberList> list(@PathVariable @Min(1) long projectId) {
        MemberService.MemberList list = members.list(projectId);
        return ResponseEntity.ok().eTag(EntityTags.format(list.version())).body(list);
    }

    @PutMapping
    ResponseEntity<MemberService.Member> put(@PathVariable @Min(1) long projectId,
                                             @Valid @RequestBody MemberService.PutMemberRequest body,
                                             @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                             HttpServletRequest request) {
        MemberService.Member member = members.put(projectId, body, EntityTags.require(ifMatch),
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(member.version())).body(member);
    }
}
