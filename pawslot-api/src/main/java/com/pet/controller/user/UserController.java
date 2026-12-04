package com.pet.controller.user;

import com.pet.context.BaseContext;
import com.pet.dto.UserLoginDTO;
import com.pet.entity.User;
import com.pet.result.Result;
import com.pet.service.LoginRateLimiter;
import com.pet.service.UserService;
import com.pet.service.UserTokenService;
import com.pet.vo.UserLoginVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;

/**
 * 用户端登录接口。
 */
@RestController
@RequestMapping("/user/user")
@Api(tags = "C端用户相关接口")
@Slf4j
public class UserController {

    @Autowired
    private UserService userService;
    @Autowired
    private UserTokenService userTokenService;
    @Autowired
    private LoginRateLimiter loginRateLimiter;

    /**
     * 微信登录
     * @param userLoginDTO
     * @return
     */
    @PostMapping("/login")
    @ApiOperation("微信登录")
    public Result<UserLoginVO> login(@RequestBody UserLoginDTO userLoginDTO, HttpServletRequest request){
        // 按来源 IP 限流，避免登录接口被脚本反复刷
        String clientIp = resolveClientIp(request);
        loginRateLimiter.check(clientIp);
        log.info("微信用户登录，ip={}", clientIp);

        //微信登录
        User user = userService.wxLogin(userLoginDTO);
        loginRateLimiter.reset(clientIp);
        return Result.success(buildLoginVO(user));
    }

    /**
     * 退出登录，令牌从 Redis 中删除后立即失效。
     */
    @PostMapping("/logout")
    @ApiOperation("退出登录")
    public Result logout() {
        userTokenService.remove(BaseContext.getCurrentId());
        return Result.success();
    }

    /**
     * 解析客户端 IP：优先取代理头，取不到再回退到 socket 地址。
     */
    private String resolveClientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(ip) && !"unknown".equalsIgnoreCase(ip.trim())) {
            int index = ip.indexOf(',');
            return index > 0 ? ip.substring(0, index).trim() : ip.trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (StringUtils.hasText(realIp) && !"unknown".equalsIgnoreCase(realIp.trim())) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }

    private UserLoginVO buildLoginVO(User user) {
        return UserLoginVO.builder()
                .id(user.getId())
                .openid(user.getOpenid())
                .phone(user.getPhone())
                .email(user.getEmail())
                .token(userTokenService.issue(user.getId()))
                .build();
    }
}
